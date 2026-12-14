# 第三方组件与许可

本清单对应 Music2KTV 0.1.0 的 `:app:releaseRuntimeClasspath`。完整解析结果包含 143 个模块节点（含 BOM、平台转发模块与传递依赖），见 [运行时依赖许可明细](docs/dependency-licenses.md)。该明细不表示每个依赖中的全部代码最终都保留在经过 R8 压缩的 APK 中。

2026-12-11 新增 AI 消人声组件的版本、摘要与声明见 [AI 消人声依赖许可](docs/vocal-separation-licenses.md)。旧的 0.1.0 解析结果不包含这些新增组件。sherpa-onnx C API 静态组件的归属、Darts-clone 的 BSD-2-Clause、OpenFst 的 `COPYING` 和 `basic-filebuf.h` 的 MIT 许可均随 [APK 许可目录](data/src/main/assets/licenses/vocal/) 分发。

上游许可证原文和随制品提供的归属声明保存在 [第三方许可证原文](docs/license-texts.md)。原文保留原语言，不作翻译或修改。以下声明不授予 Music2KTV 自有代码的新许可证。

## 主要组件

| 组件 / 版本 | 用途 | 上游许可 | 源码 |
|---|---|---|---|
| AndroidX（Compose UI/Foundation/Animation 1.10.3、TV Material 1.1.0、Activity 1.12.4、Lifecycle 2.10.0、Room 2.8.5 等） | TV 界面、生命周期、数据库 | Apache-2.0 | [AndroidX](https://cs.android.com/androidx/platform/frameworks/support) |
| AndroidX Media3 1.9.0 | 播放、MediaSession | Apache-2.0 | [androidx/media](https://github.com/androidx/media/tree/1.9.0) |
| Jellyfin media3-ffmpeg-decoder 1.9.0+1 | 原生音频解码回退 | GPLv3（发行 POM 与仓库 LICENSE）；Java 封装保留 AOSP Apache-2.0 头部 | [Jellyfin AndroidX Media](https://github.com/jellyfin/jellyfin-androidx-media) · [该版本源码包](https://repo.maven.apache.org/maven2/org/jellyfin/media3/media3-ffmpeg-decoder/1.9.0+1/media3-ffmpeg-decoder-1.9.0+1-sources.jar) |
| FFmpeg（由上述扩展提供的 libffmpegJNI.so） | arm64-v8a / armeabi-v7a 解码 | 以扩展实际构建选项、FFmpeg 源码和 GPL/LGPL 声明为准；本项目使用的扩展整体标注 GPLv3 | [FFmpeg](https://ffmpeg.org/) · [扩展构建源码](https://github.com/jellyfin/jellyfin-androidx-media) |
| pinyin4j 2.5.1 | 歌名/歌手首字母、繁简兼容匹配 | **源码头部 GPL-2.0-or-later；POM 的 BSD 标注存在冲突** | [belerweb/pinyin4j](https://github.com/belerweb/pinyin4j) · [2.5.1 源码包](https://repo.maven.apache.org/maven2/com/belerweb/pinyin4j/2.5.1/pinyin4j-2.5.1-sources.jar) |
| Sparta（内含于 pinyin4j 2.5.1） | XML / XPath 解析 | LGPL-2.1-or-later，Copyright (C) 2002 Hewlett-Packard Company | 同 pinyin4j 2.5.1 源码包中的 com/hp/hpl/sparta/ |
| OkHttp 5.3.2 / Okio 3.16.4 | WebDAV、歌词、图片网络访问 | Apache-2.0 | [OkHttp](https://github.com/square/okhttp) · [Okio](https://github.com/square/okio) |
| smbj 0.15.0 / asn-one 0.6.0 | SMB2/3 与 ASN.1 | Apache-2.0 | [smbj](https://github.com/hierynomus/smbj) · [asn-one](https://github.com/hierynomus/asn-one) |
| MBassador 1.3.2 | SMB 事件总线 | MIT，Copyright (c) 2012 Benjamin Diedrichsen | [bennidi/mbassador](https://github.com/bennidi/mbassador) |
| Bouncy Castle bcprov-jdk18on 1.85.2 | SMB 密码算法 | MIT，The Legion of the Bouncy Castle Inc. | [bcgit/bc-java](https://github.com/bcgit/bc-java) |
| SLF4J API 2.0.18 | SMB 日志接口 | MIT，QOS.ch | [qos-ch/slf4j](https://github.com/qos-ch/slf4j) |
| NanoHTTPD 2.3.1 | 局域网 HTTP 服务 | BSD-3-Clause，Copyright (c) 2012–2016 nanohttpd | [NanoHttpd/nanohttpd](https://github.com/NanoHttpd/nanohttpd) |
| ZXing core 3.5.4 | 配对二维码 | Apache-2.0 | [zxing/zxing](https://github.com/zxing/zxing) |
| Kotlin 标准库 2.4.10 / JetBrains annotations 23.0.0 | 运行时、注解 | Apache-2.0 | [JetBrains/kotlin](https://github.com/JetBrains/kotlin) · [java-annotations](https://github.com/JetBrains/java-annotations) |
| kotlinx.coroutines 1.11.0 / kotlinx.serialization 1.12.0 | 协程、JSON | Apache-2.0 | [kotlinx.coroutines](https://github.com/Kotlin/kotlinx.coroutines) · [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) |
| Guava 33.3.1-android / failureaccess 1.0.2 | Media3 传递依赖 | Apache-2.0 | [google/guava](https://github.com/google/guava) |
| JSpecify 1.0.0 | 空值注解 | Apache-2.0 | [jspecify/jspecify](https://github.com/jspecify/jspecify) |

Kotlin 编译插件版本为 2.3.20；标准库的最终解析版本由依赖图决定为 2.4.10。构建插件、JUnit、MockWebServer、coroutines-test 和 Compose 调试工具不在本次 Release 运行时清单内。项目未修改上述上游库源码。

## GPL 组件与发行边界

Jellyfin 扩展的发行 POM 明确声明 GPLv3，仓库根 LICENSE 为 GNU GPL 第 3 版。不能因其部分 Java 文件保留 Apache-2.0 头部而将整个二进制扩展描述为 Apache-2.0。APK 中的原生库来自该 Maven 制品。

pinyin4j 2.5.1 的实际 Maven 源码包中，`net/sourceforge/pinyin4j/PinyinHelper.java` 及相关源文件声明 GNU GPL 第 2 版或任意更高版本。本次清单保留该原始声明，并明确披露它与 POM 的 BSD 标注差异；未把 POM 当作覆盖源码许可的授权。

该 pinyin4j 源码包同时内含 Sparta XML/DOM/XPath 解析器，`com/hp/hpl/sparta/Parser.java` 声明 LGPL 第 2.1 版或任意更高版本；其声明也包含在许可证原文中。

Music2KTV 目前未为自有代码指定发行许可证。本次仅完成本地构建、安装和验收，没有对外发布二进制。正式分发前，应由项目所有者确定与 GPL 组件兼容的整体授权，并向接收者提供适用许可证、版权声明、对应版本的完整源码、修改及必要构建材料；不能把此清单或一个通用仓库首页链接当作已完成对应源码交付。

扩展的 Java sources.jar 不是原生 FFmpeg 的完整对应源码。若发布当前二进制，应固定并保存与原生库实际对应的扩展/FFmpeg 源码版本、补丁、编译配置及工具链。源码查验入口：

- [扩展 1.9.0+1 POM](https://repo.maven.apache.org/maven2/org/jellyfin/media3/media3-ffmpeg-decoder/1.9.0+1/media3-ffmpeg-decoder-1.9.0+1.pom)
- [扩展仓库 LICENSE](https://github.com/jellyfin/jellyfin-androidx-media/blob/master/LICENSE)
- [pinyin4j 2.5.1 POM](https://repo.maven.apache.org/maven2/com/belerweb/pinyin4j/2.5.1/pinyin4j-2.5.1.pom)
- [pinyin4j 源码许可头](https://github.com/belerweb/pinyin4j/blob/master/src/main/java/net/sourceforge/pinyin4j/PinyinHelper.java)

## 元数据核对方法

使用 Gradle 解析 Release 依赖图，逐坐标读取对应 POM，必要时继承 parent POM 的 license；同时检查 JAR/AAR 随附的 LICENSE/NOTICE。Bouncy Castle 的许可来自其制品 `META-INF/LICENSE.md`，NanoHTTPD 来自制品 `LICENSE.txt`，SLF4J 来自制品 `META-INF/LICENSE.txt`。pinyin4j 使用对应版本源码包校正许可结论。

更新依赖或解码制品后应重新核对其实际版本、随包声明及原生代码许可，旧清单不自动适用于新版本。网易云、QQ、LRCLIB 是运行时访问的在线服务，不作为库打包；服务可用性与内容使用条件由各服务决定。音乐、歌词、封面和用户导入图片的使用权不由这些代码许可证提供。
