# AI 消人声组件与许可

2026-12-11 集成 Spleeter 2stems fp16 端侧提前分离。模型不入库、不随 APK 打包；首次开启从公开上游下载，应用核对压缩包及两个 ONNX 文件的 SHA-256 后才加载。下载不改变权重的原始授权；音乐内容的使用权由用户自行取得。

## 直接组件与原生依赖

| 组件 | 来源与固定版本 | 许可与归属 |
| --- | --- | --- |
| sherpa-onnx 2.0.4 | [固定版本源码](https://github.com/k2-fsa/sherpa-onnx/tree/v2.0.4)、[Android AAR](https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-2.0.4.aar) | Apache-2.0；Copyright (c) 2023 Xiaomi Corporation。自有 JNI 封装调用公开 C API；`source_separation_api.h` 是该版本头文件源分离声明的节选，已保留版权。 |
| ONNX Runtime 1.28.2 | 上述 AAR 的 `libonnxruntime.so`（版本字符串核对）；[源码](https://github.com/microsoft/onnxruntime/tree/v1.28.2) | MIT；Copyright (c) Microsoft Corporation。完整 `ThirdPartyNotices.txt` 随 APK 保留，包括其内部依赖的各自声明；不把全部原生依赖简化为只有 MIT。 |
| Spleeter 2stems fp16 | [Deezer/Spleeter](https://github.com/deezer/spleeter)、[sherpa-onnx ONNX 转换模型](https://github.com/k2-fsa/sherpa-onnx/releases/tag/source-separation-models) | MIT；Copyright (c) 2019-present, Deezer SA。上游仓库及预训练权重未另设非商用限制，保留原文声明。 |
| kaldi-native-fbank 1.23.3 | [sherpa 固定版本构建配置](https://github.com/k2-fsa/sherpa-onnx/blob/v2.0.4/cmake/kaldi-native-fbank.cmake)、[源码](https://github.com/csukuangfj/kaldi-native-fbank/tree/v1.23.3) | Apache-2.0；随 sherpa C API 原生库提供的音频特征与重采样依赖。 |
| Kiss FFT febd4caeed32e33ad8b2e0bb5ea77542c40f18ec | [sherpa 固定版本构建配置](https://github.com/k2-fsa/sherpa-onnx/blob/v2.0.4/cmake/kissfft.cmake)、[源码](https://github.com/mborgerding/kissfft/tree/febd4caeed32e33ad8b2e0bb5ea77542c40f18ec) | BSD-3-Clause；Copyright (c) 2003-2010 Mark Borgerding。 |
| Apache Commons Compress 1.27.1 | [Maven 制品](https://repo.maven.apache.org/maven2/org/apache/commons/commons-compress/1.27.1/)、[源码](https://github.com/apache/commons-compress/tree/rel/commons-compress-1.27.1) | Apache-2.0；Copyright 2002-2024 The Apache Software Foundation。仅用于模型 tar.bz2 解压，保留制品 `LICENSE.txt` 与 `NOTICE.txt`。 |

以上许可均允许使用、修改、商业使用和再分发，并可与项目已有 GPLv3 组件共存，但各自要求的版权、授权、NOTICE 仍须保留。项目自有代码发行授权与已有 FFmpeg/pinyin4j 义务仍按根目录声明处理。

## sherpa C API 内的静态组件

两个 ARM ABI 的 `libsherpa-onnx-c-api.so` 均带有 `2.0.4`、`4d40f91e`、下列六个组件的构建路径以及 `ssentencepiece/csrc/darts.h` 异常字符串。这些代码随二进制分发，即使应用只调用源分离接口也保留声明。逐一核对了 [sherpa 固定提交的 CMake 配置](https://github.com/k2-fsa/sherpa-onnx/tree/4d40f91e0ddedf4bc7937aee5a2ca5862785a745/cmake) 的 Git blob ID 和各配置指定的源包 SHA-256。

| 固定源码 | 构建配置 | 许可与源包 SHA-256 |
| --- | --- | --- |
| [simple-sentencepiece v0.7](https://github.com/pkufool/simple-sentencepiece/tree/v0.7) | [simple-sentencepiece.cmake](https://github.com/k2-fsa/sherpa-onnx/blob/v2.0.4/cmake/simple-sentencepiece.cmake) | Apache-2.0，含下述 BSD-2-Clause 文件。`1748a822060a35baa9f6609f84efc8eb54dc0e74b9ece3d82367b7119fdc75af` |
| [kaldi-decoder v0.6.5](https://github.com/k2-fsa/kaldi-decoder/tree/v0.6.5) | [kaldi-decoder.cmake](https://github.com/k2-fsa/sherpa-onnx/blob/v2.0.4/cmake/kaldi-decoder.cmake) | Apache-2.0。`05ff4b0350eb6e18f670d0c78903b3c5dab436e4321dffd90ef14f26ea6d7c85` |
| [kaldi-hmm-gmm v1.4.0](https://github.com/csukuangfj/kaldi-hmm-gmm/tree/v1.4.0) | [kaldi-hmm-gmm.cmake](https://github.com/k2-fsa/sherpa-onnx/blob/v2.0.4/cmake/kaldi-hmm-gmm.cmake) | Apache-2.0。`8bf0e2e13fe9f2a8d24ac6cc8ec74baba2e7d97dbe75da6b2733b0733b02d59b` |
| [kaldi_native_io v1.23.2](https://github.com/csukuangfj/kaldi_native_io/tree/v1.23.2) | [kaldi-native-io.cmake](https://github.com/k2-fsa/sherpa-onnx/blob/v2.0.4/cmake/kaldi-native-io.cmake) | Apache-2.0，含下述双许可文件。`8c0eadd3aa2d9cafe62e82c2e3075a57bc41cac7e83f9553671413f07b070426` |
| [kaldifst v1.9.2](https://github.com/k2-fsa/kaldifst/tree/v1.9.2) | [kaldifst.cmake](https://github.com/k2-fsa/sherpa-onnx/blob/v2.0.4/cmake/kaldifst.cmake) | Apache-2.0，含下述双许可文件。`8007cfde794f6c5e287d0e5e22753c1cf3503c9b02512fbcd6dc5d75e5b41fa2` |
| [OpenFst v1.8.5-2026-11-21](https://github.com/csukuangfj/openfst/tree/v1.8.5-2026-11-21) | [openfst.cmake](https://github.com/k2-fsa/sherpa-onnx/blob/v2.0.4/cmake/openfst.cmake) | Apache-2.0。`9ea090fd9b17cf4edfbc47ab49f0645d1b70eb48cd21047c1897509c379a9ef1` |

- [Darts-clone](https://github.com/s-yata/darts-clone) 的许可取自实际内嵌的 [darts.h 第 5–28 行](https://github.com/pkufool/simple-sentencepiece/blob/v0.7/ssentencepiece/csrc/darts.h#L5-L28)，头文件 SHA-256 为 `a0ff15abf69e2651dedef5acacf474b7b8d20ace8cd5dd79dd201e99ccfee91d`。BSD-2-Clause 要求二进制发行时复制版权、两条条件和免责声明，随包 `darts-clone-LICENSE.txt` 完整保留。上游 Android 构建脚本会移除该项目的 ThreadPool 实现。
- [kaldi_native_io](https://github.com/csukuangfj/kaldi_native_io/blob/v1.23.2/kaldi_native_io/csrc/basic-filebuf.h) 和 [kaldifst](https://github.com/k2-fsa/kaldifst/blob/v1.9.2/kaldifst/csrc/basic-filebuf.h) 的 `basic-filebuf.h` 均为 Kaldi 改写的 libc++ 文件，提供 MIT 或 University of Illinois/NCSA 双许可。本次选择 MIT，在 `basic-filebuf-MIT.txt` 保留版权、许可、免责原文及 CREDITS 中的贡献者姓名。
- 六个源包均未附单独的 `NOTICE` 文件。`sherpa-static-NOTICES.txt` 汇集归属和三个 Kaldi 项目 `LICENSE` 开头的共同声明，Apache-2.0 全文共用 `sherpa-onnx-LICENSE.txt`。`openfst-COPYING.txt` 单独保留 OpenFst 的 `COPYING` 原文。

## 随包原文与修改边界

为使首次模型解压兼容 Android 7，应用使用 [desugar_jdk_libs_nio 2.1.5](https://dl.google.com/dl/android/maven2/com/android/tools/desugar_jdk_libs_nio/2.1.5/desugar_jdk_libs_nio-2.1.5.pom)。制品 POM 标注为 GPL-2.0 with Classpath Exception。随包 `desugar-jdk-libs-LICENSE.txt` 复制自构建用 OpenJDK 17 的 `legal/java.base/LICENSE`，含 GPLv2 及 Classpath 例外全文。例外允许独立模块按各自条款链接和分发。正式发行时仍须保留该运行库本身的版权及对应源码材料，参见 [Google 源码仓库](https://github.com/google/desugar_jdk_libs) 与 [上游许可](https://github.com/google/desugar_jdk_libs/blob/master/LICENSE)。

原文保存在 [`data/src/main/assets/licenses/vocal/`](../data/src/main/assets/licenses/vocal/)，会随 APK 发行。该目录包含 sherpa、Spleeter、ONNX Runtime、kaldi-native-fbank、Kiss FFT、Commons Compress 的许可证与可取得的 NOTICE；ONNX Runtime 保留完整第三方声明。sherpa-onnx 2.0.4 根目录独立 `NOTICE` 地址返回 404，AAR 没有随附 NOTICE。未修改上游二进制；只从 AAR 选择 `libsherpa-onnx-c-api.so` 与 `libonnxruntime.so`，未打包不使用的官方 Kotlin/JNI/C++ API 库。

公开 C API 节选来源文件 SHA-256：`584fab7e0a2e5efc2655fcf181f5949bf2fb506fbec0994c042cdf57b3ed277b`。自有 JNI 文件只负责内存所有权、输入输出校验和异常传递。

## 可复现制品校验

| 文件 | SHA-256 |
| --- | --- |
| `sherpa-onnx-2.0.4.aar` | `1a0408dd0b315e20c2f7a340476c56e5581e923f44e0dc38e9f7750640905efc` |
| `sherpa-onnx-spleeter-2stems-fp16.tar.bz2` | `d54561979bd2e08a51e7dbd99ac36bb47564e089eefd403636dbca93e811bba2` |
| `vocals.fp16.onnx` | `24cef84aedcd1fe87c0b743ef3370ad34dc1fabf6c9014d6128a75a538c7b668` |
| `accompaniment.fp16.onnx` | `d14cea55793cc531a5875f5f4da08207d1c5ab9292e8e0099a104eecb014fcc0` |

`data:prepareSherpa` 把固定 AAR 下载到忽略的 `data/build/sherpa-onnx/2.0.4/`，摘要不一致即构建失败。NDK 27.2.12479018、CMake 3.22.1 构建自有 JNI，仅面向项目既有的两个 ARM ABI。首次构建需要网络；CI 不依赖本机路径或未入库的大文件。

Commons Compress POM 还引入 Commons Codec 1.17.1、Commons IO 2.16.1、Commons Lang 3.16.0（均为 Apache-2.0）；其各自制品的 LICENSE/NOTICE 同样保存在随包目录。POM 中 Zstd、Brotli、XZ、ASM 是可选依赖，未显式引入，不随此功能打包。
