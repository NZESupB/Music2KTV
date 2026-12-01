# 261106 Music2KTV MVP

## 目标
Android TV 应用：从本地/U 盘、WebDAV、SMB 导入 mp3/flac，KTV 模板化播放（逐字染色歌词、背景动画、简易消人声），遥控器 + 手机局域网点歌。完整方案见 `.pi/plan/` 下已批准计划。

## 已确认决策
- 人声：原唱 + 实时中置抵消（可开关）；不做 AI 分离、不做评分。
- 歌词来源：内嵌 USLT/SYLT/FLAC LYRICS、网易云/QQ 非官方接口、LRCLIB。
- minSdk 24；视觉方向为玻璃质感，背景模糊用降采样快照（不用 RenderEffect/实时模糊）。
- compileSdk 由计划的 35 调整为 36（targetSdk 仍 35）：compose/activity/core 新版要求 ≥36，运行时行为不变。
- 拼音库由 TinyPinyin 改为 pinyin4j（前者不在 Maven Central）。
- Phase 2 扫描改为进程内 `ScanManager` + StateFlow，结果持久化到 Room；不承诺进程退出后继续扫描，周期性任务留待后续需求。
- 本地源权限在 `SourceRepository.openFs` 统一检查，撤权时扫描失败并保留已有歌曲，不能把系统过滤出的空目录当作歌曲已删除。

## 阶段与 TODO
- [x] Phase 0：AI 概念图（4/6 成功）、交互式线框图、.agentdocs、AGENTS.md
- [x] 关卡：视觉方向确定为玻璃质感（Glassmorphism）；4K TV AVD（`phonetics_tv4k`）已存在，无需下载镜像；engine 单测按保留处理
- [x] Phase 1（部分）：Gradle 骨架、3 模块、ktlint/lint、占位 Activity、`assembleDebug` 通过
- [x] Phase 1（部分）：玻璃质感设计系统——`Palette`/`Music2KtvTheme`、`GlassStyle` 5 套预设、`GlassBackdrop`（降采样快照模糊）、`Modifier.glass`、`GlassPanel`/`GlassSurface`、样式板（后由正式页面取代）；engine `ImageFilters`（盒式模糊、颗粒）+ 6 个单测
- [x] Phase 1（剩余）：导航框架、首页/点歌/已点/数据源正式页面接入玻璃组件，D-pad 焦点与点击编辑表单
- [x] engine 纯逻辑（为 Phase 2–5 预先完成）：标签解析、LRC/增强 LRC/YRC/SYLT、匹配评分、VocalCut、频谱、拼音、模板模型；62 个单测（含 10 个损坏文件健壮性测试，经独立审查后修复 8 处边界缺陷）
- [x] Phase 2：SourceFs（Local/USB、WebDAV PROPFIND/Range/Basic/Digest、SMB）、ScanManager、Room、首字母点歌、队列置顶/移除、数据源添加/扫描/删除
- [x] Phase 3：MediaSessionService、SourceFs 随机读播放、Media3 1.9.0 + FFmpeg 1.9.0+1、PCM16/float 消人声与频谱、Room 队列推进；三源播放、故障恢复、快速暂停已联调
- [x] Phase 4：内嵌/网易云 YRC/QQ/LRCLIB、匹配、Room 缓存、逐曲偏移、候选切换；内嵌歌词与控制已联调
- [x] Phase 5：KTV 渲染器、3 套模板、控制条/快捷面板、编辑器与设置；保存/复制/删除/未保存确认及 D-pad 已联调
- [x] Phase 6：NanoHTTPD、前台服务、手机网页、二维码、数据源表单、模板交换；8 项 HTTP 回归与实际浏览器操作/配对撤销已联调
- [x] Phase 7：麦克风检测/接线引导、实验返听与混响、存储卷监听（5 项 DSP 回归通过，物理设备待测）
- [x] Phase 8：本地 Release、用户/许可文档、归档与资源清理完成；实体低端 TV 性能仍需后续硬件验收，未标为通过

## Phase 2 验证记录（历史）
- `./gradlew ktlintFormat` 与 `./gradlew ktlintCheck lint testDebugUnitTest :engine:test assembleDebug`：全部通过。engine 68 项、data 26 项（扫描器 6、WebDAV 16、SMB 辅助逻辑 4），均 0 失败/跳过。Debug APK 已安装启动。
- 4K TV AVD `phonetics_tv4k` 只读启动，密度重置后应用坐标为 1920×1080@320dpi（960×540dp）。D-pad 已验证导航、首字母搜索、点歌、队列置顶/移除（含末行）、数据源两次确认删除与焦点恢复。
- 数据源联调：WebDAV Digest 错误密码提示与正确密码扫描 2 首、SMB 自定义端口/子目录扫描 2 首；本地全新安装授权后导入 3 首 mp3/flac，CSWF 搜索命中「城市晚风」并显示内嵌歌词标记，重复扫描未增加歌曲。
- 撤权回归：曾复现撤销所有文件访问后扫描移除全部歌曲，已在文件系统入口修复；实测导入 → 撤权重扫 → 恢复权限重扫，三次数据库歌曲数均为 3，撤权时持久化可读错误，恢复后错误清除。页面截图在 `design/glass/phase2-*.png`。
- 未做：真机/U 盘热插拔、API 24 设备、SMB 连接与重连路径的自动化测试、真机性能测量。进程终止后续扫尚不支持。

## 剩余功能实施顺序
- [x] 核验 Media3/FFmpeg 版本，接入 Service、统一 SourceFs 播放适配器、持久队列、PCM 消人声/频谱。
- [x] 增加歌词/模板 Room 迁移，完成 Provider 搜索、评分、缓存、偏移与候选轮换。
- [x] 增加 KTV 播放页、逐字渲染、三套背景/模板、控制条、快捷面板、属性编辑器与设置。
- [x] 增加局域网服务、Token 校验、手机网页、二维码、多用户点歌、远程数据源与模板交换。
- [x] 增加输入设备监听、权限、接线说明和默认关闭的实验性返听；补齐存储卷插拔监听。
- [x] 跑各阶段门禁和最终模拟器联调，产出本地 Release APK 与用户说明；硬件验证缺口单独列明，不视作已验证。

## 最终实施与验收
- 全部功能已接入，生产源码无未实现 TODO。电视增加歌手/文件夹分组、100 首分页；目录只按对应源直接父目录筛选。模板切换/重置分别确认，AppShell 守卫未保存编辑并恢复焦点。
- Room v1→v2 已在 API34 TV 模拟器实测，1 个源、4 首歌曲、1 条昵称队列完整保留。
- 播放服务快速暂停曾触发前台服务超时，现注册 MediaSession 并在 onStartCommand 立即给通知；点歌即播放曾读取旧队列，现 start 从 Room 获取最新快照，当前项移除清空 MediaItem。对应回归通过。
- Debug 三源各 4 首导入、播放/seek/消人声/暂停通过；SMB 短 MP3 自然结束推进到 FLAC 通过。WebDAV 文件失效→恢复重试，错误→下一首/重唱均通过。
- 手机实际浏览器验证昵称存储、中文/首字母搜索、点歌/置顶/移除、播放/暂停/seek/人声/歌词控制、模板导入副本/立即应用/导出 JSON、本地源添加与表单条件字段。390px 无横向溢出、16px 输入；生产 CSP 仍禁止嵌入，仅临时转发允许同源测试框架。
- QR 使用截图和 ZXing 实际解码；重置后旧 Token 返回 401、浏览器清空存储并提示重扫，新 QR 恢复连接；关闭服务显示连接中断。TV 演唱快捷菜单/歌词偏移/候选按钮/退出确认、设置动画切换和麦克风默认关闭/接线说明已验证。
- R8 首次因可选 JGSS/EL 缺失失败，现显式仅启用 NTLM、窄范围 dontwarn。Release 实测又发现 MBassador 反射构造函数被裁剪，现保留 @Handler 方法/注解和 ReflectiveHandlerInvocation(SubscriptionContext)。最终 Release 三源重扫及 MP3/FLAC play/seek/pause、歌词偏移、模板/LAN 序列化全部通过；新增「压缩验证」音频由 Release 重新读取中文标签、生成 YSYZ 拼音索引并通过 SMB 播放。
- 最终门禁通过：先 ktlintFormat，再 ktlintCheck/lint/testDebugUnitTest/:engine:test/assembleDebug/assembleRelease；engine 74 + data 40，0 失败/错误/跳过；node --check 手机脚本通过。画面修正后已再次通过同一门禁并安装验证，无新 AndroidRuntime 崩溃。日志保留在会话 scratch 的 final-format.log/final-release-build.log 和 verification/。
- Release 0.1.0 (1)，minSdk24/target35/compile36，arm64-v8a + armeabi-v7a 均含 libffmpegJNI.so，R8 mapping 存在。保留 app-release-unsigned.apk；app-release-local-test.apk 为本机 Android 调试密钥签名的压缩 Release，签名校验/安装成功，不作为正式签名发布包。
- 用户说明在根 README.md；THIRD_PARTY_NOTICES.md、docs/dependency-licenses.md、docs/license-texts.md 记录 143 个依赖节点与 12 份原文。FFmpeg GPLv3；pinyin4j 源码 GPL-2.0-or-later 与 POM BSD 冲突，内含 Sparta LGPL-2.1-or-later，已明确披露。自有代码尚未选择发行许可，本地交付不等于完成正式发行授权/对应源码准备。

## 收尾 TODO
- [x] 修复描边画笔复用导致空心歌词：未唱/已唱层显式恢复 Fill；修复下一首提示默认深色，指定正文样式和 Palette.InkDim。最终 Release 截图目视通过，design/glass/final-ktv-controls.png 已更新，完整门禁及三源回归通过。
- [x] 本任务模拟器正常退出，WebDAV/SMB/转发服务停止，相关端口关闭；移除 ADB forward 与设备测试文件，删除会话测试凭据、媒体、虚拟环境和辅助脚本。保留原始生成设计图、最终预览及脱敏验证日志；本任务文档归档至 workflow/done/。

## 验证边界
- 只读 phonetics_tv4k（API34 ARM64）窗口 1920×1080@320dpi；无低端电视性能结论。
- 实体 TV/API24、USB 热插拔、麦克风延迟/路由、真实手机触控待对应硬件；进程终止后续扫不在当前实现范围。
- 未执行 Git add/commit/push、PR 写操作或对外发布，保留原有未提交改动与无关 skills。
