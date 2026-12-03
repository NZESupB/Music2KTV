# 261202 手机端界面与播放体验 6 项优化（已归档）

## 完成情况

- [x] Phase 1 `:engine` 纯逻辑：`GridLayout`、`AmbientPalette`、`LyricLayoutMetrics.fitFontSizeSp`、`KtvTemplate` v2 / `LyricLayout.SIDE_COVER`（内置 3 个模板迁移至 `SIDE_COVER`，保留 `CLASSIC_TWO_LINE` 与 `CENTER_SCROLL` 并兼容 v1 解码）及对应 JUnit 单测。
- [x] Phase 2 `:data` 封装：移除死代码 `recent` 查询与流；`Preferences.lanAutoStart`（默认 `false`）；`ArtworkRepository.extractAmbientColors` 在 `Dispatchers.Default` 降采样 `<= 32x32` 一次性提取氛围色并回收临时 Bitmap。
- [x] Phase 3 导航与触控框架：删除 `HomeScreen`、移除 `AppScreen.HOME`，`AppShell` 默认页改为 `PICKER`；新增 `TouchBackButton`（`GlassSurface` + `GlassStyles.Capsule`，44dp），所有非 KTV 页面与 `BackHandler` 共用返回动作函数，`!isTouch` 不渲染；`KtvScreen` 触控控制条补充「离开」入口并更新 EXIT 浮层文案为「返回点歌」。
- [x] Phase 4 点歌网格与演唱重构：`PickerScreen` 歌曲结果改用多列自适应 `LazyVerticalGrid`（最小列宽约 280dp），歌手/文件夹分组保持单列以免长名称截断；IME 弹出时搜索栏/模式标签/返回按钮与网格首行均可见。`KtvScene` 实现 `SIDE_COVER`（左侧旋转封面/无封面黑胶占位、背景氛围色/无封面退回模板渐变、底部随 `PlaybackEngine.levels` 跳动音符，暂停或关闭动画时静止、右侧自适应字号歌词）并在演唱页与模板编辑器共用。
- [x] Phase 5 设置与手机点歌自动启动：保留 `SharedPreferences` 即时保存并补充「更改即时生效并自动保存」标题提示与「已自动保存」Toast，同时维护 `AppShell.templateDirty`；`MainActivity.onResume` 在 `lanAutoStart == true` 时拉起 `LanService`（维持 `START_NOT_STICKY` 与非持久化随机 Token），并在设置与手机点歌页均提供开关。
- [x] Phase 6 修复实测问题与文档/验证：修正 `KtvScene` 底部音符保留区避免触屏底栏重叠，修复 `Theme.kt` 缺失 `bodyLarge` 颜色导致手机点歌页文案发黑问题；更新 `architecture.md`、`ui-design.md` 与 `index.md`。
- [x] Phase 7 第二轮评审 P2/P3 修复：修正配对码与自动启动关闭语义文案；补齐 `LanController`/`LanService`/`MainViewModel`/`SettingsScreen`/`PhoneScreen` 前后台或权限拒绝时的状态清理、脱敏原因与全局/触发页报错；隔离 `ArtworkState` 封面与模板背景错误并复用单次降采样封面取色；统一关闭动画频谱归零；按真实可用尺寸/`fontScale`/换行翻译规划歌词预算；显式区分预览与演唱并将 `SongInfoPosition.BOTTOM`/安全区计入 HUD 预留；旧 v1 模板采用 `SIDE_COVER` 保存时升级为 v2；修正网格 padding 扣除、静态画刷/色值缓存、首选歌词源无变化不重复提示并移除死代码 `coverBrush`。

- [x] Phase 8 第三轮评审 P2（触屏右上二维码未为歌词留空间）：`KtvScreen` 实测二维码 Column（含 12dp 顶距与「扫码点歌」标签）高度并在可见时传 `KtvScene(topEndReserveDp)`；`KtvScene` 转 `verticalInsets(measuredTopEndHudDp)`；`KtvTemplate` 演唱分支取 `topPad = safeTop + max(原顶部内容, QR占用+8)`，对 TOP/BOTTOM/HIDDEN 一致生效，浮层隐藏/非触屏/预览保持原值；`TemplateCodecTest` 覆盖三种标题位置、无二维码与预览。设备复验（隐藏标题 + 经典双行 + 160sp + 两行长纯文本翻行）：QR 与标签结束于 y=298，歌词最高行 y=406/537，QR 区近黑/近白比不变、占用区内亮字像素为 0。门禁 `--rerun-tasks` 130 tasks 全执行，engine 88 / data 46 / app 6 零失败。

## 模拟器与门禁核验

- 门禁：`./gradlew ktlintCheck lint testDebugUnitTest :engine:test assembleDebug` 全量通过。
- 手机横屏实测（`ktdbg` Pixel 7 API 35 2400×1080@420dpi）：确认直达点歌、多列网格与 IME 首行可见、各类页面 `TouchBackButton`、`SIDE_COVER` 旋转封面/氛围背景/跳动音符/暂停静止/无封面黑胶占位、`CONTROLS`「离开」与 `EXIT`「返回点歌」、`TemplateEditorScreen` 实时预览、设置即时自动保存 Toast、以及 `lanAutoStart` 返回前台拉起 `LanService`。
- TV 端实测（`phonetics_tv` 1920×1080@320dpi）：确认无首页无返回按钮、`BACK` 从点歌页直接退出、D-pad 完整操作与 TV 端 `SIDE_COVER` 渲染正常。
