# Spleeter 提前分离集成

## 已确认边界

本会话用户选择「先集成后补真机」，调整原计划第0阶段顺序；TV盒子 RTF/RSS/underrun 与试听仍须验收。用户允许本工作区沙箱外 Gradle 与必要 ADB 验证，不做 Git 提交。选定 Spleeter 2stems fp16、sherpa-onnx 2.0.4、独立300MB分轨缓存，模型首次下载。

## 链路与所有权

- engine.vocal：分块、位置映射、互补交叠、重采样、强度混合、稳定key、不可变内存窗口、1024 对齐补零与按真实输出长度裁剪（`VocalModelBlock`），有JUnit回归。
- VocalSeparationWorker：2线程CPU；10秒核心、8192帧交叠、前后各0.5秒上下文。首块前补零，裁掉模型开头伪影；最多播放附近4块内存，PCM16文件LRU总计300MB。
- 远程只读 PlaybackCache 已提交跨度，共用 PlaybackDemand，background 请求优先级低于播放器；SongPrefetcher 仍唯一网络writer。远程直读超限曲明确提示不可用，本地曲直接解码。
- 音频线程只读内存，不装箱、不推理、不读盘。歌曲时间轴 = 渲染 PTS − 渲染器流偏移（Media3 `MediaCodecRenderer.onOutputStreamOffsetUsChanged` → `AudioSink.setOutputStreamOffsetUs`，经 `VocalAudioSink` 转发），按实际输出帧数连续推进；seek/flush/discontinuity/reset 重置定位；关闭保留窗口完成30ms淡出。下游 AudioSink 始终收到 Media3 原始 PTS。
- 推理在独立进程 `:vocal`（`VocalInferenceService`，Binder 只传路径、PCM 走私有临时文件）。取消时终止已确认的远端 PID。应用容器延迟到首次访问才初始化，推理进程不再打开播放缓存。缓存全命中时不启动模型或推理进程。分轨写盘只持文件锁，提交前重验任务有效性，UI 取消不等待写盘。
- 切歌/换源/删源/释放退休分离会话并推进generation；seek 立即撤销旧解码需求并重设目标块；restart 先 `stopSeparation` 再重开。维护时暂停分离准入，IO线程等owner排空后clear。
- 分轨回收按歌曲定向：`evictCache` 只停受影响的当前曲，`VocalStemStore.clear(keys)` 只删这些 key 的文件；只有手动全清才 `clear()` 整个目录。
- 开关与75%/100%强度持久化；KTV/LAN 显示原唱、模型下载、准备中、AI消人声、失败（手机 web 面板消费 `vocalStatus` 而不是布尔开关）。旧VocalCutDsp已断开音频链，暂留报告基线文件。

## 依赖许可

固定AAR与SHA-256由data:prepareSherpa获取，NDK27.2.12479018/CMake3.22.1，双ARM ABI。模型压缩包和两个ONNX分别校验，取消中断网络，关闭文件后清理、原子提交。详见 docs/vocal-separation-licenses.md 和 THIRD_PARTY_NOTICES.md；完整原文随 data/src/main/assets/licenses/vocal 打包，模型/音频/大二进制不入库。

## 审查修复（第7步退回项）

1. P0 原生输出长度：输入按 1024 帧对齐补零（`VocalModelBlock.pad`），JNI 按真实 `stem.n` 复制，Kotlin 端校验覆盖请求帧数后再裁剪（`cropOutput`）。回归覆盖 485100→485376→485100、52411→53248 与截断失败。
2. P0 渲染 PTS：`VocalAudioSink` 接收动态 `setOutputStreamOffsetUs` 转发给处理器，处理器用 `PTS − 偏移` 得到歌曲时间轴，原始 PTS 原样下发；first-play/seek/flush/strength 用真实处理器注入 10^12 偏移回归。
3. P0 定向回收：见上「分轨回收按歌曲定向」，双源回归覆盖 worker key 推导与 store 选择性删除。
4. Worker 抢占：独立推理进程 + 立即终止；seek 每轮重读最新位置并优先当前块，restart 撤销旧代次。1 秒退出的取消测试已覆盖。
5. 测试补齐：新增处理器生产路径与双源回收回归，engine 分块/窗口/混合线程独立可测。

## 首轮验证记录（2026-12-12，后续复验见下文）

- 正式 `JAVA_HOME=/opt/homebrew/opt/openjdk@17/... ./gradlew ktlintCheck lint testDebugUnitTest :engine:test assembleDebug` BUILD SUCCESSFUL（141 tasks）。
- 测试：engine 50 项、data 77 项，0 失败。消人声相关新增：分块/窗口/混合/重采样/key、模型块补零裁剪、IPC 取消、处理器偏移、双源回收、模型下载错误、偏好持久化。
- 双 Debug APK 各含目标 ABI 的 `libmusic2ktv_vocal.so`、`libsherpa-onnx-c-api.so`、`libonnxruntime.so`（+ 既有 ffmpeg/androidx），15 份许可/声明，不含模型。

## 首轮 Android TV 模拟器链路实测（API 34，ARM64）

不是实体电视盒子，性能数字只作链路正确性与量级参考。音频源为本地压入的合成立体声 FLAC/MP3（3 分钟）。用本应用自己的 LAN API 驱动（`/api/queue`、`/api/control/{play,seek,next,vocal,vocal_strength}`、`/api/state`），不依赖 D-pad 截图。

- 模型：首次开启 0→100% 约 5s，解压与推理进程初始化约 4s，首块推理约 2.1s；之后缓存命中 0.6～0.97s。
- 状态机：`原唱 → 消人声准备中 → 消人声模型下载中 → 准备中 → AI 消人声`，`/api/state.vocalCut=true` 且 `vocalStatus=AI 消人声`，说明处理器确实在混分轨（`accompanimentActive`）。
- P0-1 模拟器分轨文件恰好 441000 帧 × 2 声道 × 2 字节 = 1,764,000 字节，连续产出 chunk 0–11，全程没有触发长度断言。
- P0-2 模拟器首播与 seek 后都进入 `AI 消人声`，seek 到 150s 未分离区 2.06s 内恢复混音。
- P0-4 模拟器切歌时 `:vocal` 进程 0.03s 内消失并重建，关闭后状态回「原唱」，再开 0.6s 恢复。
- 强度：`vocal_strength=0.75` 被接受并持久化。
- 内存（模拟器，Debug）：播放前应用 PSS 119MB；开启消人声后应用 PSS 162–166MB、`:vocal` PSS 164MB（RSS 233MB）。实体盒子上限 200MB 的结论仍需在盒子上复测。

### 首轮模拟器发现并已修复的缺陷

seek 到未分离区时，`VocalPcmDecoder` 把解码器在块边界丢弃的少量采样当成时间轴断裂，直接抛「音频解码时间轴不连续」，导致该曲之后消人声整体失效（状态停在失败）。改为按绝对 PTS 留空、只对超过 4096 帧（约 93ms）的真实断裂抛错；复测 MP3 150s 未缓存区 2.06s 恢复正常。

## 2026-12-13 退回复验

### 设备定位与解码修正

在只读 `phonetics_tv4k`（Android 14、ARM64、1920×1080@320dpi）安装 Debug APK。以测试队列和本地已校验双 ONNX 文件启动，使用 `adb shell input keyevent` 进入演唱、呼出菜单、开启、切换 75% / 100%、快退和连续快进、切歌、关闭及重播。观察到准备中、AI 消人声、原唱，关闭后独立进程退出。首次模型联网下载沿用首轮记录。手机网页使用本地模拟 API 响应，浏览器验证原唱、准备、下载、失败、生效五种显示和 100% 切换 75% 后的回读。

- `VocalDecodeWindow` 把模型帧边界向上换算成微秒，避免两次下取整造成一帧偏移。48 kHz 等输入以绝对帧坐标插值，直接生成左右声道，省去中间交错数组。分轨版本升级为 `context-aligned-v3`，原始播放缓存 key 不变。
- Android MP3 随机定位会使块内音频与标称 PTS 偏离。110 秒测试曲的首块零偏移，此后各块实测偏移 −10590 至 +10730 帧，整曲相关系数 0.08975。现在从已知位置顺序跳过压缩帧，按 MPEG Layer III 的 1152 / 576 采样计数生成时间戳，保留 200 ms 预读。`Session` 复用提取器和最近 96 个包，向前越过保留区时重新从头计数。每块交还 Media3 读租约。长曲远跳需要读取此前未建立位置的压缩包，远程首次跳转可能等待回填。
- `VocalAudioSink` 原始时间戳转发、动态换流、seek、重播、flush、reset、gapless 首缓冲裁剪、强度、30 ms 淡入淡出及逐位旁路走真实生产处理器回归。外部 MediaSession 跳转也会同步目标。双源测试启动有就绪块的 worker，验证清 B 后 A 的快照仍可读，清 A 后释放，另验证取消写入不提交临时文件。

### 客观结果与复现口径

将 `vocalstep3` 的 MUSDB18 test 50 条预览按原顺序拼成 44.1 kHz 立体声 16-bit FLAC（15,001,600 帧），另取前 110 秒转成带 gapless 信息的 256 kbps MP3。从模拟器 Debug 应用私有缓存导出 35 块 FLAC 和 12 块 MP3 的真实 PCM16 分轨。参考端以 FFmpeg 解码同一文件，Python sherpa-onnx 2.0.4、CPU 双线程、相同模型和分块上下文，1024 对齐后取 `stems[1]`，按 8192 帧互补权重拼接。按原始坐标比较，未做时间平移。FLAC 标签毫秒取整导致尾块短 15 帧，比较数组缺口补零。MP3 计入编码填充导致缓存长 1190 帧，仅计参考音频有效范围。

| 格式 | 全曲相关系数 | 最低交叠区相关系数 |
| --- | ---: | ---: |
| FLAC | 0.99999669 | 0.99998407 |
| MP3 | 0.99999746 | 0.99999499 |

FLAC 分轨按原 50 段边界切回，调用 `eval_ml.eval_track`，各裁首尾 1 秒。掩膜口径中位数为全带人声 −9.671 dB，150–2000 / 2000–6000 / 6000–12000 Hz 依次 −9.788 / −6.689 / −7.817 dB，伴奏全带 −0.209 dB，伴奏 SDR 11.27 dB。达到选定方案的 −8 / −1.5 dB 门槛。另在 macOS 将同一 JNI 源码链接原生 C API，逐段通过工程混音处理器，得到人声 −9.253 dB、伴奏 −0.220 dB。两种试验的分块上下文不同。模拟器数值来自实际分轨缓存，未回采扬声器输出。

本轮模拟器切歌一次测得旧推理 PID 在 0.337 秒内消失。此时无法证实 JNI 正在运算。阻塞 Binder 取消单测在一秒内退出并检查仅终止远端 PID。最终版本补测正在推理时的切歌未能取得有效计时。模拟器 `media.metrics` 对测试 UID 可见 6 条 `underrun=0` 记录，未对实体硬件作性能推断。

正式 JDK 17 执行 `./gradlew ktlintCheck lint testDebugUnitTest :engine:test assembleDebug --console=plain` 成功，141 项任务。engine 56、data 82，共 138 项，失败、错误、跳过均为零。两个 Debug APK 各含对应 ABI 的三项原生依赖和与源码逐字节一致的 15 份声明，均无 ONNX 或测试音频。`git diff --check` 通过。

## 第二轮退回修复

- `:app` 维持 minSdk 24，启用 `desugar_jdk_libs_nio:2.1.5` 覆盖 Commons IO、bzip2、tar 调用链。解压组件和推理服务分别报告链接异常。首次安装仪器测试为 `com.music2ktv.VocalFirstInstallTest`，在独立空目录下载固定压缩包，执行生产校验、解压、复用和 52411 帧 JNI 推理，退出时清理目录。需可访问 GitHub Release 的 ARM 设备。用 `./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.music2ktv.VocalFirstInstallTest` 在 API 24/25 运行。
- 分离只使用播放器确认的时长，未知时开放规划。相同媒体代次也更新时长，回收长度不符的内存块，磁盘按当前期望帧数命中。`verified-core-v4` 隔离可能含静音核心的旧分轨，不改播放缓存 key。解码使用完整窗口探测 EOF，尾部按去除 padding 后的有效采样换算，拒绝空核心、非 EOF 短读和早于播放器时长 4096 模型帧以上的异常 EOF。
- 仅前块就绪时，在 8192 帧交叠区开始的 30 ms 内用原有快照淡回原唱。新块即使在淡出中途到达也要等淡出结束再淡入。生产处理器回归从 9.7 秒起播，覆盖后块迟到 500 和 9000 帧，逐帧检查跨缓冲连续性。
- 固定六项 sherpa 静态依赖版本和摘要，补 Darts-clone BSD-2-Clause、OpenFst、Kaldi 组件与 basic-filebuf MIT 声明。来源和脱糖库许可见 `docs/vocal-separation-licenses.md`。

### 第二轮验证边界

在加入脱糖配置后，`:app:assembleDebug` 构建成功。对当时两份 APK 运行 `dexdump`，在 `IOUtils`、`PathUtils`、`TarArchiveEntry` 中分别统计到 449 处 `j$` 相关引用，原 `java.nio.file` / `java.time` 中被核查的三个类直接引用均为零。两包均有 `j$.nio.file.LinkOption`、`j$.nio.file.attribute.FileTime` 和 `j$.time.Instant` 定义。双 ABI 的 sherpa 和 ONNX Runtime 强导入符号与 NDK API 24 桩库及同包依赖对照未发现缺失。此构建早于曲尾、缺块和许可更新，不能用于最终交付。

使用 JDK 17 和本机缓存的 Kotlin 2.3.20 编译器独立编译 engine、data 主代码与测试以及首次安装仪器测试，共 112 个 Kotlin 文件。JUnit 直接运行 engine 全部和 data 中消人声、处理器相关测试，82 项通过。ktlint 1.5.0 标准规则引擎读取仓库配置检查 18 个修改的 Kotlin 及脚本文件，0 错误。`git diff --check` 通过。

最终 Gradle 五项命令受 Wrapper 缓存锁权限限制，申请沙箱外执行时自动审批服务返回 HTTP 400 或 404，未取得最终构建结果。需重跑五项命令、核对两份包内的 20 份声明并在 Android 7 验证首次安装。本轮无 API 24/25 镜像或实体盒子，前轮模拟器记录仅适用于前轮代码。

## 第三轮退回修复（2026-12-14）

Media3 毫秒时长与模型帧数存在量化偏差，MP3 还可能含编码填充。以源歌曲版本和模型版本派生的同一个 `VocalCacheKey` 定位 `$key-end.tail`，前 8 字节是大端 Long 格式的已验证 EOF 绝对帧数，其后为原有小端双声道 PCM16。两者用同一临时文件原子提交，计入 300 MiB 分轨缓存，清理和 LRU 淘汰一并删除。普通 `.pcm` 块仍按计划精确匹配长度。末块必须同时通过绝对终点与字节数校验。没有已验证记录的历史分轨可在首次确认 EOF 后迁移，只有分轨仍未命中才启动模型。命中时不创建解码会话。

`VocalModelBlock.playbackTotal` 在播放器时长未知或与已验证终点相差不超过 4096 帧时复用真实帧数。差距更大时跟随新时长，作废旧末块。截断、取消写入、换模型、定向清理、LRU 与 15 秒更正至 30 秒均有回归。真实 worker 在 Robolectric API 34 上分别以已知、未知后更新的时长启动，覆盖 FLAC 15001600 帧、MP3 4851000 帧、短曲 352815 帧、30 秒对照、441015 帧跨块边界及 441000 帧旧缓存迁移。六组均断言最后一帧可读、下一帧不可读、模型目录与音源访问计数为零。

JDK 17 和 Kotlin 2.3.20 独立编译 112 个文件，排除旧工程编译类。JUnit 的 engine 60 项和 data 消人声相关 25 项通过。ktlint 1.5.0 标准规则引擎检查 145 个 Kotlin 文件及构建脚本，0 错误。`git diff --check` 通过。五项正式 Gradle 命令仍受 Wrapper 锁限制，临时离线缓存下 `FileLockContentionHandler` 创建套接字被拒，沙箱外执行和 Kettu 终端自动审批 HTTP 404。现有双 APK 均早于本轮源码，三项原生库架构分别匹配 ARM 和 AArch64，未发现模型或音频，仅含 15/20 份声明，不可用于本轮交付。需在能运行正式 Gradle 检查的环境重建并复核两个包。

## 最终源码构建与验包（2026-12-14）

在当前工作树设置 `JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home` 后，`./gradlew ktlintCheck lint testDebugUnitTest :engine:test assembleDebug` 返回 `BUILD SUCCESSFUL`，耗时 1 分 13 秒。144 个任务中 59 个执行，85 个已是最新。JUnit XML 显示 engine 60 项、data 86 项均通过，失败、错误和跳过均为零，包含此前受本地监听限制的测试。Android lint 无错误，app 有 42 个警告，data 有 14 个警告。

12 月 14 日 18:19 重建的两个 Debug APK 均为 `com.music2ktv` 0.4.0（versionCode 7，minSdk 24），通过 `apksigner` v2 签名验证。逐包检查 `assets/licenses/vocal/` 中的 20 份声明，均与源码逐字节一致。每包只含目标 ABI，`libmusic2ktv_vocal.so`、`libsherpa-onnx-c-api.so`、`libonnxruntime.so` 三个 ELF 的位数与机器类型均匹配。未发现模型、样例音频或超过 1 MiB 的资产。此前 12 月 13 日仅含 15 份声明的包已被替换。

| Debug 包 | 字节数 | SHA-256 |
| --- | ---: | --- |
| ARM 64 位（AArch64） | 54337234 | `694180991c50291f17f26f8c065fbe0ad394128068c0ab23ec697f6baded9e62` |
| ARM 32 位（ARMv7） | 45147956 | `0560c805aab6f8d2c78cc399a253eafe70d60ceefce2eafd19c92ca688778b7c` |

## 未解决验收

1. 实体设备上的 MP3 gapless 和 WebDAV 冷缓存远跳，特别是 75% 混合时主轨和分轨的相位、推理中切歌一秒退出及首次生效耗时。
2. 实体 TV 盒子的两线程 RTF≤0.5、RSS 增量≤200MB、无新增 underrun（模拟器量级：冷块 2.06s / 10s 音频 ≈ 0.2，但模拟器不等于盒子）。
3. 男/女声中文歌试听与另一代理审查。
4. Android 7（API 24/25）设备首次下载、解压、校验到 JNI 推理的仪器测试。
