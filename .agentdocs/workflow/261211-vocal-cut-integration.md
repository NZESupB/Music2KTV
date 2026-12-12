# Spleeter 提前分离集成

## 已确认边界

本会话用户选择「先集成后补真机」，调整原计划第0阶段顺序；TV盒子 RTF/RSS/underrun 与试听仍须验收。用户允许本工作区沙箱外 Gradle 与必要 ADB 验证，不做 Git 提交。选定 Spleeter 2stems fp16、sherpa-onnx 2.0.4、独立300MB分轨缓存，模型首次下载。

## 链路与所有权

- engine.vocal：分块、位置映射、互补交叠、重采样、强度混合、稳定key、不可变内存窗口、1024 对齐补零与按真实输出长度裁剪（`VocalModelBlock`），有JUnit回归。
- VocalSeparationWorker：2线程CPU；10秒核心、8192帧交叠、前后各0.5秒上下文。首块前补零，裁掉模型开头伪影；最多播放附近4块内存，PCM16文件LRU总计300MB。
- 远程只读 PlaybackCache 已提交跨度，共用 PlaybackDemand，background 请求优先级低于播放器；SongPrefetcher 仍唯一网络writer。远程直读超限曲明确提示不可用，本地曲直接解码。
- 音频线程只读内存，不装箱、不推理、不读盘。歌曲时间轴 = 渲染 PTS − 渲染器流偏移（Media3 `MediaCodecRenderer.onOutputStreamOffsetUsChanged` → `AudioSink.setOutputStreamOffsetUs`，经 `VocalAudioSink` 转发），按实际输出帧数连续推进；seek/flush/discontinuity/reset 重置定位；关闭保留窗口完成30ms淡出。下游 AudioSink 始终收到 Media3 原始 PTS。
- 推理在独立进程 `:vocal`（`VocalInferenceService`，Binder 只传路径、PCM 走私有临时文件）。取消 = 终止该进程 PID，不等待同步原生推理，切歌/清理可在 1 秒内退出；GPU/线程锁只在推理进程内。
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

## 验证状态

- 正式 `JAVA_HOME=/opt/homebrew/opt/openjdk@17/... ./gradlew ktlintCheck lint testDebugUnitTest :engine:test assembleDebug` BUILD SUCCESSFUL（141 tasks）。
- 测试：engine 50 项、data 77 项，0 失败。消人声相关新增：分块/窗口/混合/重采样/key、模型块补零裁剪、IPC 取消、处理器偏移、双源回收、模型下载错误、偏好持久化。
- 双 Debug APK 各含目标 ABI 的 `libmusic2ktv_vocal.so`、`libsherpa-onnx-c-api.so`、`libonnxruntime.so`（+ 既有 ffmpeg/androidx），15 份许可/声明，不含模型。
- 尚未进行 Android 真机运行：桌面实验不证明 TV 性能。

## 未解决验收

1. MP3 gapless/FLAC跨块与seek对齐，Python相关系数≥0.99，App导出伴奏客观复测。
2. TV两线程RTF≤0.5、RSS增量≤200MB、无新增underrun；RTF≥0.7按原计划回到用户决策。
3. 男/女声中文歌试听与另一代理审查。
