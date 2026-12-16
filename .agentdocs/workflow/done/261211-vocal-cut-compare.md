# 消人声方案对比与推荐

> 工作流「消人声方案调研对比与集成」第 4 步（compare）产物。汇总第 1 步评判标准、第 2 步 DSP 路线、第 3 步 AI 路线，
> 并在本步补测了 DSP 两个候选在 MUSDB18 同一批样例上的数据。本步未修改工程代码。

## 1. 结论

- **推荐：Spleeter 2stems fp16（经 [k2-fsa/sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) 的 ONNX 移植），端侧"边播边提前分离"，伴奏写独立分轨缓存。**
  在 MUSDB18 50 段上它是唯一同时做到"人声明显减弱（−9.2 dB，线性泄漏 −14.5 dB）"和"伴奏几乎无损（全带 −0.2 dB，50 段全部 ≤1.5 dB）"的可用候选。
- 传统 DSP 两条路都不行：STFT 中置软掩码把伴奏和人声一起削（人声 −8.5 dB、伴奏 −9.3 dB），两级 HPSS 消声量不足（人声 −3.4 dB）。
  它们在真实歌曲上的"人声相对伴奏"改善都不超过现有 `VocalCutDsp`。
- **没有任何候选达到第 1 步定的 E1 ≥12 dB（掩膜口径中位）**，最好的 UVR-Inst_HQ_3 为 −10.8 dB，但它在 TV 盒子上跑不动。
  所以用户拍板的实质是：接受 AI 方案约 9–14 dB 的消声和"开启后首段需等待"，换取伴奏基本不受损。
- **AI 方案有一个必须先过的门禁：TV 盒子实机 RTF**。目前 0.2–0.4 是按 M5 实测折算的估算，没有在盒子上测过。
  实施计划第 0 阶段就是盒子 benchmark，RTF ≥0.7 时停止 AI 集成并回到用户决策。
- P1 门槛的裁决：AI 模型以约 12 s 为块整块推理，做不到原 P1 的"逐块实时、延迟增量 ≤0"。
  本报告建议把 AI 方案的 P1 改为"提前分离：不阻塞播放、音频线程无新增 xrun、后台 RTF ≤0.5"，需要用户同意这一放宽。

## 2. 候选与数据来源

| 候选 | 路线 | 出处 | 实测样例 |
| --- | --- | --- | --- |
| VocalCutDsp（现有） | 时域带通中置相减 | 本工程 `engine/dsp/VocalCutDsp.kt` | T-A 合成、MUSDB18 50 段 |
| STFT 中置软掩码 | 频域 DSP，实时 | 自写，算法参考 [librosa](https://github.com/librosa/librosa)（ISC） | T-A（第 2 步）、MUSDB18 50 段（**本步补测**） |
| 两级 HPSS | 频域 DSP，可做准实时 | [tachi-hi/euterpe](https://github.com/tachi-hi/euterpe)（BSD-3）、[tachi-hi/HPSS](https://github.com/tachi-hi/HPSS)（MIT） | MUSDB18 50 段（**本步补测**，离线非因果版） |
| Spleeter 2stems fp16 | AI，块推理 | [deezer/spleeter](https://github.com/deezer/spleeter)（MIT，权重随仓库）+ sherpa-onnx（Apache-2.0） | MUSDB18 50 段（第 3 步） |
| UVR_MDXNET_9482 | AI，块推理 | [Anjok07/ultimatevocalremovergui](https://github.com/Anjok07/ultimatevocalremovergui)（MIT，README 要求署名）；权重仓 [TRvlvr/model_repo](https://github.com/TRvlvr/model_repo) 无 LICENSE | MUSDB18 50 段（第 3 步） |
| UVR-MDX-NET-Inst_HQ_3 | AI，块推理 | 同上 | MUSDB18 50 段（第 3 步） |
| Demucs / Open-Unmix | AI | [adefossez/demucs](https://github.com/adefossez/demucs)、[sigsep/open-unmix-pytorch](https://github.com/sigsep/open-unmix-pytorch) | **L1 淘汰，未测**：Demucs README 称权重许可不明、可能 CC-NC；Open-Unmix `umxl` 为 CC BY-NC-SA 4.0，`umxhq` 只用 MUSDB 训练 |
| REPET | DSP，整曲 | [zafarrafii/REPET-Python](https://github.com/zafarrafii/REPET-Python) 无许可证 | 未测：需整曲分析、不适合实时，代码无许可证 |

### 2.1 本步补测说明

- 脚本：`~/Library/Application Support/Kettu/scratch/vocalstep4/stft_musdb.py`、`hpss_musdb.py`，复用 `vocalstep3/eval_ml.py`
  的 `eval_track` / `decompose`（掩膜分解口径）与 `vocalstep1/dsp_probe.py` 的分带能量，样例与 AI 路线完全相同（MUSDB18 test 50 段 7 s 预览，首尾各裁 1 s）。
- STFT：直接调用第 2 步 `stft_probe.spectral_cut`（nfft 1024 / hop 256），掩码由混音计算，扫了 strength 1.0/0.75/0.45、floor 0.25。
- 两级 HPSS：第 1 级 8192/2048 点、第 2 级 1024/256 点，时间/频率中值核 17，软掩码 p=2，伴奏 = 第 1 级谐波 + 第 2 级打击。
  这是**离线非因果版本**，即实时版的质量上限；只试了一组参数，没有调参。

## 3. 同口径对比（MUSDB18 50 段中位数，dB；负数为衰减）

| 方法 | E1 人声全带 | E2 150–2k / 2–6k / 6–12k | E1 达标率 | A1 伴奏全带（最差曲） | A2 伴奏最差段 | A1 达标率 | 伴奏 SDR |
| --- | --- | --- | --- | --- | --- | --- | --- |
| VocalCutDsp（现有） | −6.0 | −7.8 / −3.6 / **+1.8** | 0% | +0.5（−2.8） | 150–2k −10.8；6–12k +1.8 提升 | 98% | 3.4 |
| STFT 软掩码 s=1.0 | −8.5 | −8.5 / −7.6 / −7.2 | 0% | **−9.3**（−11.6） | 20–150 −12.0 | 0% | −1.1 |
| STFT 软掩码 s=0.75 | −5.6 | −5.6 / −5.2 / −4.9 | 0% | −6.0（−7.0） | 20–150 −7.2 | 0% | −1.7 |
| STFT 软掩码 s=0.45 | −2.9 | −2.9 / −2.8 / −2.7 | 0% | −3.1（−3.5） | 全段约 −3.5 | 0% | −2.5 |
| 两级 HPSS（离线上限） | −3.4 | −3.2 / −4.5 / −3.1 | 0% | −2.2（−6.5） | 20–150 −8.4 | 22% | 4.6 |
| **Spleeter 2stems fp16** | **−9.2**（线性 −14.5） | −9.5 / −6.6 / −7.5 | 32% | **−0.2**（−1.0） | 6–12k −4.4 | 100% | 11.4 |
| UVR_MDXNET_9482 | −9.2（线性 −14.2） | −9.3 / −7.2 / −7.6 | 20% | −0.2（−0.7） | 6–12k −8.8 | 100% | 12.5 |
| UVR-MDX-NET-Inst_HQ_3 | −10.8（线性 −21.9） | −11.0 / −9.4 / −9.8 | 38% | −0.3（−0.7） | 6–12k −8.0 | 100% | 15.1 |

读法：

- STFT 软掩码在每个强度下伴奏损失都和人声衰减相当甚至更大，A1 达标率 0%。原因是它只看"居中与否"，真实混音中贝斯、底鼓、军鼓、主奏乐器大多居中。
  第 2 步合成样例上的结论（人声 −10.2、伴奏 −11.3）在真实歌曲上复现。
- 两级 HPSS 人声只降 3.4 dB，而伴奏也降 2.2 dB，比现有方案的"相对改善"还低。调参可能有所改善，但离 E1 差距约 9 dB，不值得继续投入。
- AI 候选在三段都是衰减、没有提升，伴奏损伤集中在 6–12 kHz（镲片与齿音、气声难分）。
- 线性泄漏口径（`Y ≈ g_v·V + g_a·A` 的 g_v）比掩膜口径乐观约 5 dB，差值是"带有人声影子的失真"。本报告以掩膜口径为主判据，线性泄漏只作参考。
- 人声相对伴奏的改善（人声衰减减伴奏衰减）：现有 6.5、STFT −0.8…−0.2、HPSS 1.2、Spleeter 9.0、UVR9482 9.0、HQ_3 10.5。

## 4. 逐项打分（0–5 分，按第 1 步 4.1 节权重）

| 指标（权重） | VocalCutDsp | STFT 软掩码 | 两级 HPSS | **Spleeter** | UVR 9482 |
| --- | --- | --- | --- | --- | --- |
| L1 许可（门槛） | 通过 | 通过（自写） | 通过（自写或保留 BSD/MIT 声明） | **通过**（Apache-2.0 + MIT，需声明） | 有条件通过（署名；权重仓无 LICENSE、训练数据不明） |
| P1 实时（门槛） | 通过 | 预计通过（每帧 2 次 1024 点 FFT，未实机测） | 实时版需前瞻约 0.2–0.4 s，CPU 未测 | **原定义不通过**；按放宽后的"提前分离"定义待盒子实测（估算 RTF 0.2–0.4） | 不通过（估算 RTF 3–5） |
| E1 消声 20% | 1（6.0） | 2（8.5，但以伴奏同等损伤为代价） | 0（3.4） | 3（9.2 / 线性 14.5） | 3（9.2 / 线性 14.2） |
| E2 分带 10% | 0（6–12k 提升） | 2 | 0 | 3 | 3 |
| E3 主观 5% | 未测 | 未测 | 未测 | 未测 | 未测 |
| A1 伴奏 15% | 4 | 0 | 2 | 5 | 5 |
| A2 音色 10% | 1 | 0 | 1 | 3 | 2 |
| P2 内存/包体 5% | 5 | 5 | 4 | 2（JNI 约 26 MB/ABI；模型 39 MB 首次下载） | 2 |
| P3 起播 5% | 5 | 5（约 21 ms 帧延迟） | 3 | 2（首块约 12 s 音频需先分离，盒子上约 3–5 s） | 0 |
| S1 流式缓存 5% | 5 | 5 | 4 | 3（独立分轨缓存，不改 `ktv://` key） | 2 |
| S2 形态 5% | 5 | 5 | 4 | 3 | 1 |
| T1 可测 5% | 3 | 4 | 3 | 3（`:engine` 测调度/拼接/混合，模型不进 JVM 单测） | 3 |
| D1 可调 5% | 1 | 4 | 3 | 3（强度 = `acc + (1−s)·vocal`） | 3 |
| **加权总分（满分 5）** | **2.47** | **2.35** | **1.71** | **3.24** | 2.82（门槛不过） |

总分计算：Σ(分数 × 权重) ÷ 0.85。L1、P1 是门槛项，E3 未测，三者不计入加权，其余权重合计 0.85。
STFT 与现有方案总分接近，是因为成本类指标（P2/P3/S1/S2）占分不少；但它的 A1 为 0 分、伴奏损伤与人声衰减相当，效果上不可接受。

## 5. 各方案的成本、风险与改动面

### 5.1 A｜Spleeter 提前分离（推荐）

- 效果：人声 −9.2 dB（线性 −14.5），伴奏 −0.2 dB；比现有方案多约 3 dB 人声衰减、伴奏 SDR 从 3.4 提升到 11.4 dB，且不再有 6–12 kHz 齿音提升。
- 成本：APK arm64 包增加约 26 MB JNI（armv7 约 18 MB），模型 39 MB 首次开启时下载；分轨缓存按 44.1 kHz 16-bit 立体声 PCM 约 10 MB/分钟（以后可改存压缩格式）。
- 改动面：
  - `:engine`：分块调度（块长、重叠、交叉淡化）、按播放位置定位块、强度混合、首块淡入、分轨缓存 key 派生（`SongCacheKey` + 模型版本）。
  - `data`：sherpa-onnx JNI 薄封装（其 Kotlin API 没有源分离封装，需包到 C API `SherpaOnnxCreateOfflineSourceSeparation`）；分离 worker 作为 `PlaybackCache` 的**只读者**；分轨缓存目录及其清理纳入维护窗口；`KaraokeAudioProcessor` 按播放位置用伴奏块替换输出；模型下载与 SHA-256 校验；`Preferences` 持久化开关与强度。
  - `app`：演唱页角标显示"准备中 / AI 消人声 / 原唱"，强度两档。
  - 许可：`THIRD_PARTY_NOTICES.md` 增加 sherpa-onnx（Apache-2.0）、onnxruntime（MIT）、Spleeter（MIT）。
- 风险：
  1. 盒子 RTF 未实测，是最大不确定性（第 0 阶段门禁）。
  2. 首次开启或 seek 到未分离位置时有等待；未就绪时显示"准备中"并播放原唱，界面明示，不静默降级。
  3. 6–12 kHz 镲片、气声会一起变弱（少数曲目 A2 最差 −4.4 dB）。
  4. 分轨缓存增加磁盘占用，需要和 500 MB 播放缓存的 LRU 规则一起定上限。
  5. 伴奏是否有"水声/嘶嘶"残渣需要 E3 试听判断。

### 5.2 B｜STFT 软掩码实时替换（不推荐）

- 效果：在真实歌曲上伴奏和人声同等衰减，听感是"整体变小变空"，不是"人声退后"。
- 成本最低（约 300 行 Kotlin，无模型，APK 增量 <50 KB），但效果不满足用户诉求，上线后大概率仍"基本无感觉"或被判定为"伴奏坏了"。

### 5.3 C｜两级 HPSS（不推荐）

- 消声量只有 3.4 dB，且实时版需要 0.2–0.4 s 前瞻与两组 STFT；投入与效果不成比例。

### 5.4 D｜保留现状，只修工程缺口

- 修 `onReset` 失效、开关持久化、单声道提示、补单测。成本最低，但效果不变（人声约 −6 dB 且 6–12 kHz 提升）。

### 5.5 现有 VocalCutDsp 的去留

- 选 A 时，现有 `VocalCutDsp` 不再作为消人声手段：分轨未就绪时播放原唱并显示"准备中"，不把两种处理串联，也不切到 DSP 充数。
  `VocalCutDsp` / `Biquad` 若无其他调用方则在集成阶段移除（`Biquad` 是否另有用途在集成时确认）。

## 6. 需要用户拍板的点

1. 方案：A（推荐）/ B / C / D。
2. 若选 A：是否接受 P1 放宽为"提前分离不阻塞播放、音频线程无新增 xrun、后台 RTF ≤0.5"，以及开启后首段约 3–5 s 的"准备中"等待。
3. 若选 A：是否接受 APK 增大约 26 MB（arm64），模型 39 MB 首次开启时从 GitHub Release 下载（下载源是否改为自托管镜像）。
4. 若选 A：分轨缓存上限（建议独立 300 MB，或与播放缓存共用 500 MB 上限）。
5. E1 ≥12 dB 门槛没有方案达到，是否按"掩膜口径 ≥8 dB 且 E3 试听 ≥4/5"作为验收标准。

## 7. 选定 A 后的分阶段实施计划

| 阶段 | 内容 | 通过判据 |
| --- | --- | --- |
| 0. 盒子 benchmark（门禁） | NDK 编一个调用 sherpa-onnx C API 的小程序或临时 debug 入口，在真实 Android TV 盒子（4×A55 级）上分离 60 s 音频，记录 1/2/4 线程 RTF、峰值 RSS、温升 | 2 线程 RTF ≤0.5 且 RSS 增量 ≤200 MB 才进入阶段 1；RTF ≥0.7 停止并回到用户决策；介于之间时与用户确认 |
| 1. `:engine` 纯逻辑 | `engine.vocal`：块规划（块长 512 帧×1024 hop、重叠、交叉淡化）、位置→块映射、强度混合、首块淡入、分轨 key 派生 | JUnit：交叉淡化拼接处无跳变（已知正弦拼接误差 < −80 dB）；位置映射覆盖 seek/块边界/曲尾；strength 0 与原混音逐位一致、1 时等于伴奏；key 随模型版本变化、忽略加载令牌 |
| 2. JNI 与模型 | sherpa-onnx C API 薄封装（仅 arm64/armv7）；模型下载、SHA-256 校验、存放与清理 | 仪器测试或真机：已知片段分离结果与 Python 参考输出相关系数 ≥0.99；校验失败时报错不加载 |
| 3. 分离 worker 与分轨缓存 | 只读消费 `PlaybackCache` 已提交跨度（缺数据向 `PlaybackDemand` 登记，不另起网络 writer）、解码、分块推理、写分轨缓存；纳入维护窗口、切歌/换源/删源取消 | WebDAV 流式播放 + 开启消人声：`SongPrefetcher` 仍是唯一 writer；切歌后 worker 在 1 s 内退出；清理缓存后无残留文件 |
| 4. 播放替换与状态 | `KaraokeAudioProcessor` 按播放位置读伴奏块并按强度混合；未就绪播原唱并上报"准备中"；开关与强度持久化；修复 `onReset` 失效 | 真机：开启后音频线程无新增 underrun（`AudioTrack` underrun 计数不变）；seek 到已分离/未分离区均正确；重启进程后开关保持 |
| 5. UI 与 LAN | 演唱页角标三态、两档强度；手机 LAN `vocal` 动作与状态上报同步 | D-pad 走查（`adb shell input keyevent`）；手机端状态一致 |
| 6. 门禁与验收 | `THIRD_PARTY_NOTICES.md`；`./gradlew ktlintCheck lint testDebugUnitTest :engine:test assembleDebug` 全过；另一代理审查；用户在 TV 上试听 | 门禁全绿；审查无阻断项；用户试听确认"人声明显减弱、伴奏可接受" |

### 7.1 验收标准

- 客观（MUSDB18 50 段，scratch 中用同一口径从 App 导出的伴奏复测）：人声全带掩膜口径中位 ≤ −8 dB，三段均为衰减；伴奏全带中位 ≥ −1.5 dB。
- 性能（TV 盒子）：后台分离 RTF ≤0.5；播放音频线程无新增 underrun；开启到"AI 消人声"生效 ≤ 首块分离时间（预计 3–5 s），期间界面显示"准备中"。
- 工程：`:engine` 新增单测作为回归保留；T-A 合成信号**不能**作为 AI 效果的单测判据（模型认不出合成人声），单测只断言调度、拼接、混合等纯逻辑。
- 许可：代码、权重、JNI 依赖的许可声明齐全；模型与样例音频不入库。
- 主观：用户在 TV 盒子上试听 ≥2 首中文歌（男声、女声各 1），确认人声明显减弱、伴奏无明显损伤。

## 8. 复现

```bash
cd ~/Library/Application\ Support/Kettu/scratch/vocalstep4
../vocalstep3/venv/bin/python stft_musdb.py   # STFT 软掩码 3 档 vs 现有
../vocalstep3/venv/bin/python hpss_musdb.py   # 两级 HPSS（离线）vs 现有
```

AI 候选数据见 `261211-vocal-cut-research-ml.md` 附录。scratch 目录 vocalstep1–4 在工作流结束时清理（vocalstep3 venv 本步额外安装了 scipy）。
