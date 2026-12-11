# AI 人声分离路线调研：候选、许可、原型实测与集成方式

> 工作流「消人声方案调研对比与集成」第 3 步（research-ml）产物。本步未修改工程代码。
> 结论先行：**可用的 AI 路线只有 Spleeter 2stems 和 UVR-MDX-Net（经 k2-fsa/sherpa-onnx 的 ONNX 移植）**。
> Demucs 和 Open-Unmix 卡在权重许可（L1 门槛）。在 50 段 MUSDB18 真值分轨上，两者的人声衰减都是现有
> `VocalCutDsp` 的 1.5 倍以上，并且没有现有算法在 6–12 kHz 的 +1.8 dB 提升，伴奏全带损伤中位 0.2 dB。
> 但两者**都不能逐块实时运行**，只能"边播边提前分离"或"预处理"。Spleeter 比 UVR 快约 17 倍，是唯一在
> TV 盒子上有希望"开关即用"的候选。

---

## 1. 候选清单（GitHub 元数据取自 2026-12-11 `gh api`）

| 项目 | 角色 | Star | 最近推送 | 代码许可 | 权重许可与训练数据 | L1 结论 |
| --- | --- | --- | --- | --- | --- | --- |
| [deezer/spleeter](https://github.com/deezer/spleeter) | Spleeter 原版（TF） | 28.6k | 2026-10-28 | MIT | 预训练权重随 MIT 仓库发布，用 Deezer 内部数据训练，README 未另设权重限制 | **通过**（需附 MIT 声明） |
| [k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) | C++ 推理库 + Android/Kotlin/C API；提供 Spleeter、UVR 的 ONNX 模型（[release: source-separation-models](https://github.com/k2-fsa/sherpa-onnx/releases/tag/source-separation-models)） | 16.6k | 2026-12-10 | Apache-2.0 | 模型是 Spleeter / UVR 原权重转换得来，许可随原权重 | **通过** |
| [Anjok07/ultimatevocalremovergui](https://github.com/Anjok07/ultimatevocalremovergui) | UVR 主仓库，UVR-MDX-Net 权重出处 | 27.6k | 2026-10-06 | MIT | README："third-party application developers who wish to use our models, please honor the MIT license by providing credit to UVR"。权重分发仓库 [TRvlvr/model_repo](https://github.com/TRvlvr/model_repo) **没有 LICENSE 文件**，训练数据未公开 | **有条件通过**：以 UVR 作者的 MIT 声明为依据，必须署名；训练数据不明是残余风险 |
| [kuielab/mdx-net](https://github.com/kuielab/mdx-net) | MDX-Net 架构原论文代码 | 253 | 2023-02-27 | MIT | Leaderboard B 分支用 MUSDB18 **测试集**训练 | 只作架构参考 |
| [adefossez/demucs](https://github.com/adefossez/demucs)（[facebookresearch/demucs](https://github.com/facebookresearch/demucs) 已归档） | Demucs v4 / htdemucs | 3.7k / 10.4k | 2026-10-26 | MIT | README 原文："The license of the weights is not clear: MusDB contains some data that were only usable for research purpose…The 6 source variant…likely means CC-NC-BY license" | **淘汰**（权重许可不明，有 NC 风险） |
| [sevagh/demucs.cpp](https://github.com/sevagh/demucs.cpp)、[sevagh/demucs.onnx](https://github.com/sevagh/demucs.onnx) | Demucs 的 C++/ggml、ONNX 移植 | 182 / 73 | 2026-11 / 2026-02 | MIT | 用 Demucs 原权重，许可同上 | **淘汰**。性能参考：作者在 16 核 Zen3 上分离 4 分钟歌曲用时 4 分 9 秒，TV 盒子上无法使用 |
| [sigsep/open-unmix-pytorch](https://github.com/sigsep/open-unmix-pytorch) | Open-Unmix | 1.5k | 2024-06-17 | MIT | 默认 `umxl`："weights are only licensed for non-commercial use (CC BY-NC-SA 4.0)"；`umxhq` 只用 MUSDB18-HQ 训练（数据集限非商用研究） | **淘汰** |
| [tsurumeso/vocal-remover](https://github.com/tsurumeso/vocal-remover) | UVR 的 VR 架构前身 | 1.8k | 2026-09-10 | MIT | 训练数据未说明 | 未测（无 ONNX/Android 路径） |
| [nomadkaraoke/python-audio-separator](https://github.com/nomadkaraoke/python-audio-separator)、[ZFTurbo/Music-Source-Separation-Training](https://github.com/ZFTurbo/Music-Source-Separation-Training) | UVR / MDX23C / Roformer 模型的 Python 封装与训练 | 1.5k / 1.7k | 2026-12 | MIT | 每个模型单独发布，多数没有权重许可；MDX23C、Roformer 类模型需几 GFLOPs/帧，只适合 GPU | 只作离线参考，不进端侧 |

Android 现成集成：sherpa-onnx v2.0.4 提供 `sherpa-onnx-2.0.4.aar`（58 MB，四个 ABI 合计）和
静态链接 onnxruntime 的 JNI 库（arm64-v8a `libsherpa-onnx-jni.so` 26.5 MB、armeabi-v7a 18.1 MB）。
**但它的 Kotlin API（`sherpa-onnx/kotlin-api/`）目前没有 `OfflineSourceSeparation` 封装**。源分离只在
C / C++ / Python / Go / .NET / HarmonyOS 层暴露（`sherpa-onnx/c-api/c-api.h`、
`cxx-api-examples/source-separation-*.cc`），所以 Android 端需要自己写一层 JNI 包到 C API，或者改用
onnxruntime-android 自己实现 STFT 前后处理。

---

## 2. 原型实测

### 2.1 方法

- 原型脚本在 `~/Library/Application Support/Kettu/scratch/vocalstep3/`（不入库，任务结束清理）：
  - `eval_ml.py`：直接复用 `vocalstep1/dsp_probe.py` 的 `band_energy`、`db` 和 `vocal_cut`（同一口径）；
  - `run.py`：分轨/分带打分；`xcheck.py`：线性泄漏交叉验证和 4 线程 RTF。
- 推理：`sherpa-onnx==2.0.4` Python 包，CPU provider，与 Android AAR 是同一套 C++ 实现和 ONNX 模型。
- 样例：**MUSDB18 test 的 50 段 7 秒官方预览**（`musdb` 包自动下载，带 vocals / accompaniment 真值；
  数据集许可限非商用研究，只在本机评测）。文档第 5 节的 T-C 档。每段首尾各裁 1 s 再评分，因为 sherpa-onnx
  的 Spleeter 在片段首帧有幅度上千的边缘伪影（真实整曲只影响开头几十毫秒，集成时需要淡入）。
- **非线性分离器怎么拆分轨**：对每个 STFT 点求有效掩膜 `M = Y / X`（Y 是输出伴奏，X 是输入混音），
  把同一个 `M` 作用到真值人声 V 和真值伴奏 A 上，`Y = M·V + M·A` 严格成立。这样就得到"残留人声"和
  "处理后伴奏"，再用与 `VocalCutDsp` 相同的分带能量口径打分。这个口径把与人声相关的失真也算作"残留人声"，
  所以偏保守。另外用全局最小二乘投影 `Y ≈ g_v·V + g_a·A` 给出"线性泄漏 g_v"作为交叉验证。
- 硬件：Apple M5（macOS）。TV 盒子实测见 2.4。

### 2.2 结果一：MUSDB18 50 段真值（中位数，dB）

| 方法 | E1 人声全带 | E2 150–2k | E2 2–6k | E2 6–12k | E1≥12 dB 达标率 | 线性泄漏中位 (P90) | A1 伴奏全带 | A2 伴奏最差段（最差曲） | 伴奏 SDR |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| VocalCutDsp（现有） | −6.0 | −7.8 | −3.6 | **+1.8** | 0% | — | +0.5（最差 −2.8） | 150–2k −10.8；6–12k **+1.8 提升** | 3.4 |
| **Spleeter 2stems fp16** | −9.2 | −9.5 | −6.6 | −7.5 | 32% | **−14.5 (−7.2)** | −0.2（最差 −1.0） | 6–12k −4.4 | 11.4 |
| **UVR_MDXNET_9482** | −9.2 | −9.3 | −7.2 | −7.6 | 20% | **−14.2 (−1.4)** | −0.2（最差 −0.7） | 6–12k −8.8 | 12.5 |
| UVR-MDX-NET-Inst_HQ_3 | −10.8 | −11.0 | −9.4 | −9.8 | 38% | −21.9 (−13.5) | −0.3（最差 −0.7） | 6–12k −8.0 | 15.1 |
| UVR_MDXNET_KARA_2 | −7.4 | −7.7 | −6.8 | −7.9 | 20% | — | −0.6（最差 −1.0） | 6–12k −5.8 | 11.1 |

读法：

- **所有 AI 候选在三段都是衰减，没有提升**（E2 的"不得为正"满足），现有 DSP 在 6–12 kHz 是 +1.8 dB。
- **E1 门槛（≥12 dB）**：保守的掩膜分解口径下没有候选的中位数达标（9.2–10.8 dB）；线性泄漏口径下
  Spleeter、UVR 9482 约 −14 dB，HQ_3 约 −22 dB。两个口径的差主要是"人声相关的失真"（失真里有人声的影子，
  但听感是"嘶嘶的残渣"，不是清楚的歌声）。最终能否接受需要 E3 主观试听拍板。
- **A1 伴奏损伤**：AI 候选全带中位 −0.2…−0.6 dB，50 段全部 ≤1.5 dB；损伤集中在 6–12 kHz
  （镲片、气声与齿音难分），UVR 9482 最差曲 −8.8 dB，Spleeter 最差 −4.4 dB。A2 的"任一段 ≤3 dB"有少数曲目不满足。
- UVR 9482 的线性泄漏 P90 只有 −1.4 dB：少数曲目几乎没分出人声。Spleeter 的 P90 是 −7.2 dB，尾部更稳。
- 交叉对照：现有 DSP 在真实曲目上人声 −6.0 dB，比第 1 步合成样例的 −3.8 dB（相对伴奏）略好，结论不变。

### 2.3 结果二：第 1 步合成分轨（T-A）

| 方法 | 人声全带 | 150–2k | 2–6k | 6–12k | 伴奏全带 |
| --- | --- | --- | --- | --- | --- |
| VocalCutDsp | −1.6 | −6.0 | −6.8 | +1.8 | +1.0 |
| Spleeter | −0.2 | −0.0 | −0.2 | −0.6 | −0.0 |
| UVR 9482 | −1.8 | −0.0 | −0.2 | −11.0 | −0.0 |

AI 模型**认不出合成的"谐波+噪声"人声**，几乎不动它。这说明 T-A 合成信号只适合测线性 DSP，
**不能**用来给 AI 路线打分，也不能作为 AI 方案的 `:engine` 单测判据（见第 4 节）。

### 2.4 速度（RTF = 处理耗时 / 音频时长，越小越快）

| 模型 | 模型体积 | M5 单线程 RTF | M5 4 线程 RTF | 4 分钟歌曲（M5 4 线程） | TV 盒子估算（A55 单核约为 M5 的 1/6–1/10） |
| --- | --- | --- | --- | --- | --- |
| Spleeter 2stems fp16 | 2×19.7 MB（tar.bz2 35 MB） | 0.038 | 0.031 | ≈7 s | 4 核 RTF ≈0.2–0.4，4 分钟歌曲约 1–1.5 分钟 |
| UVR_MDXNET_9482 | 29.7 MB | 0.65 | 0.49 | ≈2 分钟 | RTF ≈3–5，整曲 12–20 分钟，**不可用** |
| UVR-MDX-NET-Inst_HQ_3 | 66.8 MB | 2.05 | 1.49 | ≈6 分钟 | 不可用 |
| UVR_MDXNET_KARA_2 | 52.8 MB | 1.37 | — | — | 不可用 |

- **TV 盒子实机没有测到**。在 Android TV arm64 模拟器（emulator-5554）上试过 sherpa-onnx 官方的
  `android-aarch64-termux-shared` 命令行，它链接 Termux 的 `libc++`，在标准 Android 上报
  `cannot locate symbol`，NDK 27/28 的 `libc++_shared.so` 都不匹配。模拟器 CPU 也不代表 A55，所以盒子上的数字
  是按 M5 与 Cortex-A55 的单核差距**估算**的，必须在集成阶段用真实盒子复测（P1 门槛项）。
- Spleeter 的 sherpa-onnx 实现以 512 帧（hop 1024 → 约 11.9 s）为一块整块推理，UVR 以约 6 s 一段带重叠推理，
  **都没有逐 10 ms 的流式接口**。所以 P1 的"端侧逐块实时、延迟增量 ≤0"做不到，只能走"提前分离"。

### 2.5 原型未覆盖的项

- E3 主观试听（≥3 人 A/B）未做，需要在 compare 或集成后由用户试听；
- T-B（用户曲库真实中文歌）未取得：本步无法访问用户的 WebDAV 曲库。sherpa-onnx 自带的
  `qi-feng-le-zh.wav`（中文歌片段，无真值）可以用来试听，但不能打客观分；
- Demucs 因 L1 淘汰，没有安装 PyTorch 实测。

---

## 3. 打分（按第 1 步 4.1 节，0–5 分）

| 指标（权重） | VocalCutDsp | Spleeter（sherpa-onnx） | UVR 9482（sherpa-onnx） |
| --- | --- | --- | --- |
| L1 许可（门槛） | 通过 | 通过 | 有条件通过（署名；训练数据不明） |
| P1 实时性（门槛） | 通过 | **不满足"逐块实时"**；能否走"提前分离"例外待 compare 步骤确认；盒子估算 RTF 0.2–0.4 | **不满足**，盒子上整曲需十几分钟 |
| E1 消声量 20% | 1（6.0 dB） | 3（9.2 / 线性 14.5） | 3（9.2 / 线性 14.2） |
| E2 分带 10% | 0（6–12k 提升） | 3（三段 6.6–9.5，都没有提升） | 3（7.2–9.3） |
| E3 主观 5% | 未测 | 未测 | 未测 |
| A1 伴奏 15% | 4 | 5 | 5 |
| A2 伴奏音色 10% | 1（150–2k 最差 −10.8，6–12k +1.8） | 3（6–12k 最差 −4.4） | 2（6–12k 最差 −8.8） |
| P2 内存/包体 5% | 5 | 2（JNI 约 26 MB/ABI + 模型 39 MB 需后下载） | 2（JNI + 30 MB 模型） |
| P3 起播 5% | 5 | 2（首块约 12 s 音频，盒子上需几秒） | 0 |
| S1 流式缓存 5% | 5 | 3（需额外分轨缓存，不改 `ktv://` key） | 2 |
| S2 形态 5% | 5 | 3 | 1 |
| T1 可测 5% | 3 | 3（`:engine` 只能测调度/拼接/淡入，模型输出不进 JVM 单测） | 3 |
| D1 可调 5% | 1 | 3（可做强度：`acc + (1−s)·vocal`） | 3 |

---

## 4. 推荐与集成方式

**推荐进入 compare 的 AI 候选：Spleeter 2stems fp16（sherpa-onnx 的 ONNX 移植）**。UVR 9482 作为"质量参考"，
只在 compare 的主观试听里用，不建议端侧集成（质量不比 Spleeter 好，速度慢约 17 倍）。

### 4.1 集成形态比较

| 形态 | 做法 | 结论 |
| --- | --- | --- |
| 端侧逐块实时 | 在 `KaraokeAudioProcessor` 里逐块推理 | **不可行**：模型以 ~12 s 为块，盒子上推理时间会使音频线程 xrun |
| **端侧提前分离（推荐）** | 开启消人声或开始播放时，后台线程从播放缓存读取已缓存字节并解码成 PCM，按 ~12 s 块跑 Spleeter，伴奏 PCM 写进独立的"分轨缓存"文件；播放时 `KaraokeAudioProcessor` 按播放位置读分轨缓存替换输出，块未就绪时显示"消人声准备中"，**明确告知用户，不静默降级为原唱**（可选择临时使用 DSP 并在界面标明） | 需要盒子实测证明 RTF < 1 并留有余量 |
| 离线整曲预处理 | 扫描或点歌入队时预先分离，结果长期缓存 | 改动面最大，占用磁盘（伴奏 PCM 约 10 MB/分钟，存 AAC/Opus 需额外编码） |
| 服务端/PC 预处理 | 在 NAS 或 PC 上跑 Demucs/UVR，把 `*_instrumental` 文件放回 WebDAV | 无端侧成本，质量最好；但需要用户自己部署，且 Demucs 权重许可不明，只能作为用户自行使用的工具建议，不随应用分发 |

### 4.2 推荐形态的改动面（供 compare / 集成步骤估算）

- `:engine`：新增纯逻辑——分块调度（块长、重叠、交叉淡化）、按播放位置查找块、强度混合、首块淡入，
  以及"模型输出已知时的拼接"判据，全部可用 JUnit 合成信号断言。模型推理本身不进 JVM 单测。
- `data`：
  - 引入 sherpa-onnx（Apache-2.0），只打包 arm64-v8a / armeabi-v7a 的 JNI；Kotlin 层没有现成的源分离
    封装，需要写一个 JNI 薄封装到它的 C API（`SherpaOnnxCreateOfflineSourceSeparation` 等），或者用
    onnxruntime-android + 自写 STFT。
  - 新的分离 worker：作为 `PlaybackCache` 的**只读者**读取已缓存跨度（遵守单一 writer：不另起网络 writer，
    缺数据时向 `PlaybackDemand` 登记），产物写进独立目录，key 用 `SongCacheKey` + 模型版本，
    **不改 `ktv://song/{id}?...` 语义**；纳入维护窗口与清理。
  - `KaraokeAudioProcessor`：按位置用分轨块替换输出；需要从 `PlaybackEngine` 拿到当前播放位置与 seek 事件。
  - 模型下载：39 MB 模型不进 APK（P2：APK 增量 ≤30 MB），首次开启时下载并校验 SHA-256，存放位置与清理规则要定。
- `app`：开关状态显示"准备中 / AI 消人声 / 原唱"，强度档位；开关持久化（R5）。
- 许可：`THIRD_PARTY_NOTICES.md` 增加 sherpa-onnx（Apache-2.0）、onnxruntime（MIT）、Spleeter（MIT），
  若用 UVR 权重要加 UVR 署名。
- APK 体积：arm64 包增加约 26 MB JNI（静态链接全功能 onnxruntime）；可以自编 onnxruntime 最小构建
  （只保留 Spleeter 用到的算子）压到几 MB，但需要额外的构建工作。

### 4.3 风险

1. **盒子性能未实测**：估算 RTF 0.2–0.4 的不确定性很大；如果实测 RTF 接近 1，提前分离会追不上播放。
   集成前应先做一次真机 benchmark（用 sherpa-onnx 的 C API 在 NDK 下编一个小程序，或直接在 App 内测）。
2. 首次开启的等待：至少要等第一块（约 12 s 音频）分离完成。
3. 6–12 kHz 镲片和气声会一起变弱（A2 少数曲目不达标）。
4. UVR 权重没有 LICENSE 文件，只有作者在 README 中的 MIT 声明；若最终选 UVR，需要接受这个残余风险。

---

## 附录：复现

```bash
cd ~/Library/Application\ Support/Kettu/scratch/vocalstep3
python3 -m venv venv && ./venv/bin/pip install numpy soundfile sherpa-onnx==2.0.4 musdb
# 模型：https://github.com/k2-fsa/sherpa-onnx/releases/tag/source-separation-models
#   sherpa-onnx-spleeter-2stems-fp16.tar.bz2  UVR_MDXNET_9482.onnx  UVR-MDX-NET-Inst_HQ_3.onnx  UVR_MDXNET_KARA_2.onnx
./venv/bin/python run.py 50     # 表 2.2 分轨/分带（首次运行下载 MUSDB18 预览到 ./musdb）
./venv/bin/python xcheck.py     # 线性泄漏 + 4 线程 RTF
```

各模型的伴奏输出在 `OfflineSourceSeparationOutput.stems` 中的下标不同：Spleeter、UVR_MDXNET_9482 是 `stems[1]`，
`Inst_HQ_3`、`KARA_2` 是 `stems[0]`（按与真值投影确认，见 `eval_ml.ACC_STEM`）。集成时必须按模型配置，不要假定固定顺序。
