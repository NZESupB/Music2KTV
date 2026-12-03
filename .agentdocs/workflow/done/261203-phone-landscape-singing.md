# 261203 原生手机横屏演唱体验（v0.3.0）

## 目标与范围
1. **手机全屏**：`MainActivity` 在触屏设备上启用沉浸式全屏（`BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE` + `hide(systemBars)`），冷启动、后台返回、输入法与系统弹窗收起后恢复沉浸式全屏，保留刘海安全区（`WindowInsets.safeDrawing`）、搜索输入与返回，兼容 minSdk 24，确保 TV 遥控器不受影响。
2. **远程音频缓冲速率**：在 `WebDavFs` / `SmbFs` 实际播放读取路径按字节和单调时钟统计近期下载速度，缓冲中展示可读 `KB/s` 或 `MB/s`；本地/USB、内存命中、扫描/封面/内嵌歌词请求不计入下载量；无样本、停滞、seek、换歌、失败、就绪/暂停正确重置或隐藏，按固定节拍采样避免逐包重组。
3. **固定演唱布局**：移除多套/自定义模板切换，统一为横屏左侧约 40% 大圆封面（无封面显示稳定黑胶占位），右侧上方歌名与歌手，下方左对齐当前歌词（较小字号 + 换行卡拉OK染色）及渐淡上下文歌词与当前行翻译；封面色生成全屏氛围背景，切歌更新，避免逐帧解码；保证翻译、长句、不同字号、有无二维码与操作浮层下的可读性与可操作性。
4. **移除全部用户模板功能**：梳理并清理 TV/手机侧栏「模板」、`TemplateEditorScreen`、`TemplateRepository`、`TemplateEntity`/`TemplateDao`、快捷面板模板选项、LAN `/api/templates` 与 `/api/control/template` 及手机网页模板页签；保留歌词字号、字体家族、翻译开关（即时生效并持久化）及歌词来源、偏移、播放/点歌控制；Room v2→v3 使用非破坏性迁移删除 `template` 表，旧版本含自定义模板升级后可启动并保留曲库、队列、歌词与非模板设置。

## 关键方案与关键修复
- `:engine`: 新增 `BufferingSpeedTracker` / `RemoteReadObserver`（单调时钟 2s 滑窗 + 50ms 聚桶 + 250ms 最小样本窗 + 500ms TTFB 保护 + 2s 停滞超时 + `onTimedBytesRead` 均匀切片与 `setBlockingReadInFlight` 在途慢块容限 + 可读速率格式化）；将保留的 `LyricFont`、`SpectrumLevels`、`LyricPage`/`LyricPagePlanner`、`LyricLayoutMetrics` 组织至 `com.music2ktv.engine.ktv`（`KtvLayout.kt`），移除 `KtvTemplate` / `TemplateCodec` / `BuiltinTemplates`，增强 `LyricLayoutMetrics.plan` 支持多行换行歌词与翻译高度预算，并消除超长同步/纯文本行截断。
- `:data`: `SourceRepository.openFs` 仅由播放链路 `SourceDataSource` 接入，经 `PlaybackBufferingMonitor`（`mediaToken`/`openToken`/`readEpoch` 严格隔离跨曲/seek/pause 后迟到回调，并随 `964446b` 修复归属泄漏）上报；`WebDavFs.readBody` 用 8 KiB 有界丢弃读取将 `Range` 忽略 HTTP 200 与早起点 206 跳过字节准确计入 `onBytesRead`；`SmbFs.SmbSource.read` 上报实际阻塞耗时 `onTimedBytesRead` 与在途状态 `setBlockingReadInFlight`，避免 64 KiB 慢块完成后按 250ms 最小窗虚高；`PlaybackEngine` 按 ~400ms 节拍发布速率；`Preferences` 替换 `templateId` 为 `lyricFontSizeSp` / `lyricFont` / `showTranslation`；`MusicDatabase` 升至 v3（`MIGRATION_2_3` `DROP TABLE IF EXISTS template`）。
- `:app` & 文档：`MainActivity` 统一管理触屏沉浸式全屏恢复与 `adjustResize`；`AppShell` 移除模板页签与未保存弹窗；`ArtworkState` 仅按切歌解码封面与提取氛围色；`KtvScene` / `KtvScreen` 针对换行后仍超出 `maxLines` 的当前同步句与超长纯文本句改用 `LyricPagePlanner` 自动随卡拉OK进度翻页或支持触屏上下滑动/TV 方向键翻页（无 `Ellipsis` 截断）；`KtvScene` 的 `root.focusable` 仅在 `overlay == PlaybackOverlay.NONE` 时启用。同步更新 `README.md`「从 v0.2.0 升级说明」与 `.agents/skills/androidtv-lan-phone-pairing-server/references/lan-api-surface.md` 接口表。

## 验收结果
- **格式与构建门禁（JDK 17）**：`./gradlew ktlintFormat` 后 `./gradlew ktlintCheck lint testDebugUnitTest :engine:test assembleDebug :app:assembleRelease` 全量通过；`:engine` `89` tests、`:data` `59` tests、`:app` `5` tests（共 `153` tests，0 failures / 0 skipped）；`aapt2` 验证 Release 双 ABI 包（`6.1M` / `6.0M`）`versionCode='4'`、`versionName='0.3.0'`、`targetSdkVersion:'35'`（未签名包）。
- **手机模拟器（`ktdbg`，API 35，2400x1080@420dpi）**：
  - 沉浸式全屏冷启动、Home 返回、搜索 IME 打开/收起、边缘手势临时呼出/自动隐藏、系统 `RECORD_AUDIO` 弹窗关闭后恢复沉浸式全屏，`Frames: [0,0][2400,1080]` 与刘海安全区均正确。
  - v0.2.0（含自定义模板表、旧 `"template"` 偏好、`animations=false`、自定义歌词来源）覆盖升级至 v0.3.0，DB 升为 v3 且 `template` 表移除，曲库/队列/歌词缓存/非模板偏好完整保留。
  - 固定 40/60 演唱布局（暖色封面氛围、无封面黑胶占位、长句换行、双语翻译、36/44/48sp 字号与字体重启持久化、二维码与控制/快捷浮层避让与操作）均正常。
  - 本地播放不显示缓冲速率；12 KB/s 限速 WebDAV 实测展示 `正在缓冲 · 23 KB/s` / `12 KB/s`，seek 展示 `10 KB/s`，就绪与暂停立即隐藏；LAN 网页仅余 4 个页签且 `app.js` 零模板引用。
  - PR #4 复核加测：83 字逐字 CJK 同步句分页滚至末尾「角」字、45 秒纯文本上下滑动翻页至 `5/5` 末尾「完」字；`64 KB/s` 忽略 `Range` 返回 HTTP 200 的 WebDAV 实测 `seek` 期间显示 `正在缓冲 · 58–62 KB/s`，暂停后立即归空；停留 `v0.2.0` `TEMPLATE` 页 Home 后台后就地安装 `v0.3.0` 并从最近任务点击恢复，AOSP `installPackageLI` 强停并丢弃瞬态 `mIcicle`（`Activities=[]`），干净启动至 `PICKER` 无崩溃。
- **TV 模拟器（`phonetics_tv4k`，API 34，1920x1080@320dpi，`wm density reset`）**：验证 D-pad 添加本地数据源扫描、点歌入队、队列置顶焦点保持、固定 40/60 演唱页及 83 字长歌词分页显示至「角」字、OK 呼出 HUD/快捷设置与退出弹窗返回关闭流程，logcat 无崩溃。
- **未验证边界**：真机手机/电视与低端 GPU 性能、API 24 实体机、真实 SMB NAS 服务器（SMB 整块延迟与在途容限仅由假时钟与模拟读块单测覆盖）、物理 U 盘热插拔、硬件麦克风延迟与真实外部浏览器手机触控；定制 ROM/Backup 若跨版本强保留 `Bundle` 导致 `AppScreen.TEMPLATE` 反序列化的异常路径未实测；Release 为未签名验收包，`v0.3.0` 尚未发布 GitHub Release。
