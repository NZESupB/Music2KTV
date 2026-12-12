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

## 随包原文与修改边界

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
