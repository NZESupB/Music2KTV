# 界面设计规范（TV 遥控器 / 手机触屏）

## 设计稿
- AI 概念图：`design/concepts/`（01 首页、02 点歌、05 模板编辑器、06 手机点歌页）——早期霓虹扁平方向，**已被玻璃质感方向取代**，仅作布局参考。
- 交互式高保真线框图（含遥控器焦点流模拟）：会话可视化 `music2ktv-tv-wireframes.html`，已改为玻璃质感（CSS `backdrop-filter` 预览，参数与 `GlassStyle` 对应）。
- 玻璃样式板与正式页面截图：`design/glass/`（仅本机留存，不入库）；phase2-* 为扫描/撤权保护，final-folder.png 为目录筛选，final-template-confirm.png 为未保存确认，final-ktv-controls.png 为演唱控制，final-phone.jpg 为 390px 手机网页。
- 状态：已移除独立首页、用户模板功能与侧栏「演唱」导航项，应用启动直达点歌页（主页），主页底部常驻迷你播放器作为全屏演唱入口；点歌/队列/数据源、固定横屏演唱页、手机点歌、麦克风与设置已接入统一玻璃组件，并完成 API34 TV 模拟器 D-pad 与 API35 手机横屏沉浸式联调。

## 视觉语言：玻璃质感
- 背景：深色渐变 `#1C1046`→`#0B0820`→`#12324A` + 品红/青/紫大光晕；KTV 页由封面提取的 `AmbientPalette` 氛围渐变决定，无封面时回落稳定深色渐变与黑胶占位。
- 品牌色：品红 `#FF4FD8`、青 `#3FE0FF`、紫 `#6A3CFF`、琥珀 `#FFB84F`；只用于强调、焦点光晕、歌词染色、进度条，**玻璃本身只用白/黑叠加**。
- 文字：正文 `#F5F3FF`，次要 `#C9C4E6`（玻璃上压暗后对比度仍需 ≥4.5:1）。

### 玻璃层绘制顺序（`Modifier.glass` / `GlassStyle`）
背景模糊快照 → 黑色压暗 scrim → 乳白填充 fill → 顶部光泽 gloss（顶边 alpha → 透明，止于 glossFraction 高度）→ 颗粒 4%（Overlay，防色带）→ 1dp 渐变描边（上 42% 白 → 下 6% 白）。

| 预设 | 用途 | 圆角 | scrim | fill / 焦点 fill | gloss |
|---|---|---|---|---|---|
| `Panel` | 侧栏、二维码面板、搜索框 | 16dp | 0.30 | 0.08 / 0.14 | 0.16 |
| `Card` | 继续演唱、歌曲卡片、列表行、属性行 | 12dp | 0.25 | 0.10 / 0.22 | 0.16 |
| `Capsule` | 标签、胶囊、控制条按钮、Toast、进度轨 | 50% | 0.35 | 0.10 / 0.24 | 0.16（至 55%） |
| `Key` | 首字母键盘 | 8dp | 0.25 | 0.08 / 0.26 | 0.10 |
| `Sheet` | 快捷面板、对话框（盖在歌词上） | 20dp | 0.50 | 0.12 / 0.12 | 0.10 |

### 背景模糊实现约束（`GlassBackdrop`）
- **不用 RenderEffect、不做逐帧实时模糊**：minSdk 24 无 RenderEffect，电视盒子 GPU 弱，4K 下不可接受。
- 背景变化或尺寸变化时，后台线程绘制到约 320px 宽的小图，用 `ImageFilters.blur`（3 次盒式模糊≈高斯，半径 24dp 等效）处理，玻璃组件按自身 `positionInRoot` 取对应区域，放大绘制的双线性插值再柔化一层。成本与屏幕分辨率无关。
- 限制：快照只含背景层，**玻璃后面的动态内容（粒子、频谱、歌词）不会被模糊**。设计时动态层不要放在玻璃面板正下方；KTV 快捷面板靠 0.50 scrim 保证可读。

## 大屏与焦点
- 布局基准 960×540dp（应用窗口 1920×1080@320dpi；4K 电视同样如此，见「模拟器」）；安全区左右 48dp、上下 27dp；正文 ≥14sp（约 3 米外可读）。
- 焦点态（`GlassSurface`）：放大 1.06 + 填充加深 + 2dp 白色描边 + 12dp 品红外发光；焦点不只靠颜色区分。
- 单屏焦点区域不超过 2 层；点歌使用屏幕首字母键盘，不调用系统输入法。
- 导航栏只在按 OK 时切换页面；仅移动焦点不切换。首尾项拦截越界的上下键；切页后由 focusToken 将焦点交给页面主要操作，避免内容节点销毁时页面跳回。
- 队列置顶前将焦点移到该行的「移除」，焦点随带稳定 key 的行移动；删除队列或数据源前先将焦点交给相邻行，末行向上回退。
- 数据源表单的 `GlassTextField` 按 OK 才进入编辑并打开系统输入法，完成或失焦退出编辑，避免方向键一聚焦即被输入法困住。点歌页保持自有首字母键盘。
- 扫描状态用青色表示正常、琥珀色表示部分失败、粉红色表示错误；删除数据源需在同一焦点下按两次确认。未授权时隐藏本地存储卷，提供系统授权入口。

## 电视列表与扫码点歌

- TV 使用「点歌 / 已点 / 更多」顶栏，触屏保留侧栏。`TvPickerScreen` 单列五行，初始焦点在歌曲或空库操作上；`TvPickerFocus` 跨页保留歌曲 ID。首字母键盘独立查询，关闭后不改原列表。深浅主题由「更多 → 设置」切换，演唱仍用 `KtvScene` 氛围背景。
- 手机网页从底部切换「点歌 / 已点 / 控制 / 更多」，昵称选填，数据源在「更多」。服务默认关闭，重置配对需重新扫码；确认切歌用队列项 ID 保护当前歌曲。

## 手机触屏（`LocalIsTouch`）

- 判定：`MainActivity` 用 `hasSystemFeature(FEATURE_TOUCHSCREEN) && !hasSystemFeature("android.software.leanback")` 注入 `LocalIsTouch`；带触摸屏的电视/盒子因 leanback 仍走遥控器分支，**TV 行为不受影响**。
- 可点基元统一是 `GlassSurface`（内部 `pointerInput` + `detectTapGestures`，按下缩放 0.98 反馈）；**禁止改用 `Modifier.clickable`**，也不要向 tv-material `interactionSource` emit 交互事件。
- 焦点视觉（1.06 放大、描边、辉光）只在 `!isTouch` 时启用；触摸下按钮 44dp 高、导航项 44dp，文本输入框 44dp。
- 根容器触摸时 `WindowInsets.safeDrawing` + `imePadding()`，外边距横向 12dp、纵向 8dp；Manifest 锁定横屏并配置 `android:windowSoftInputMode="adjustResize"`，不做竖屏布局。
- 手机沉浸式全屏：`MainActivity` 对触屏设备启用 `enableEdgeToEdge(SystemBarStyle.dark(TRANSPARENT), ...)` 并在冷启动、`onResume`、`onWindowFocusChanged(true)` 以及 `WindowInsets.ime` 关闭过渡结束后重施 `BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE` + `hide(systemBars)`（兼容 minSdk 24），允许边缘手势临时呼出系统栏且不遮挡刘海安全区与搜索输入；TV（`!isTouch`）完全跳过全屏隐藏逻辑。
- 导航与返回：全设备已移除首页，启动直接进入点歌页（`PICKER`）；非点歌且非 KTV 页在触摸端标题行左端提供 `TouchBackButton`（44dp `GlassStyles.Capsule`，与系统 `BackHandler` 共用同一回退 lambda）。点歌页子浏览态（已选歌手/文件夹）通过 `TouchBackButton` 与 `BackHandler(inSubBrowse)` 共用 `handleBack` 返回分类；位于点歌页根层级时，触屏「← 退出」显式调用 `Activity.finish()`，遥控器则不拦截系统返回键（交由系统默认分发退出 Activity）。KTV 轻触控制浮层补充「返回主页」入口，复用 `HOME` 浮层（「继续演唱」/「返回主页」，均保持播放，不再提供「暂停并返回」）。侧栏已无「演唱」项：全屏演唱只能由主页迷你播放器的「全屏演唱」或「继续演唱」进入；点歌主页不提供显式退出按钮（不再出现「← 退出」），点歌根层级不拦截系统返回，保留系统原生退出语义；其余页面的 `TouchBackButton` 与系统 `BackHandler` 一律回到主页（`PICKER`）。迷你播放器固定在内容区底部（`AppShell`，除全屏演唱外所有页面可见），显示当前歌曲、播放/暂停、进度、下载速率/已缓存状态与全屏演唱入口，无歌曲时显示占位与「已点 N 首」「去点歌」入口；切页与返回主页不停播、不清空队列。
- 歌词区翻行与进度条 seek 用独立 `pointerInput` 放在背景层，避免吞掉底栏/浮层事件；触摸文案统一用「点按 / 轻触」而非「按 OK」。

## 播放页遥控器与 `KtvScene`
| 键 | 功能 |
|---|---|
| OK | 呼出控制条，按 OK 执行当前按钮；「收起」或返回关闭 |
| ←/→ | 快退/快进 5 秒（无浮层时） |
| 菜单 / 长按 OK | 右侧快捷面板：人声模式、歌词翻译开关、字号 `−/+`、字体切换、换一个歌词、偏移 ±100ms、重新查找歌词、手机点歌 |
| 媒体下一首 / 频道+ | 切歌 |
| 返回 | 逐层关闭浮层；`NONE` 时弹出「返回主页？」浮层（可「继续演唱」或「返回主页」，音乐保持播放；`KtvScene` 的 `root.focusable` 仅在 `overlay == NONE` 时启用，避免嵌套焦点截获首次返回键） |

- `KtvScene` 采用固定横屏 40/60 布局：左侧约 40% 大圆专辑封面（无封面展示稳定黑胶占位），伴随封面色生成全屏氛围背景，底部随 `levels` 跳动音符（暂停或关闭动画时静止）；右侧约 60% 顶部左对齐歌名与歌手（避让右上角配对二维码），下方左对齐较小字号的当前歌词（支持换行卡拉 OK 染色）、渐淡上下文歌词与有界换行翻译。
- 演唱页顶部浮层（触屏右上配对二维码等）与底栏 HUD 实测高度通过 `KtvScene(topEndQrWidthDp/HeightDp, bottomHudReserveDp)` → `LyricLayoutMetrics.verticalInsets` 纳入标题区与歌词留白，`safeTop` 只加一次；浮层不可见或非触屏时传 0，保持 TV 与无二维码布局紧凑。
- 点歌页提供首字母、歌手、文件夹模式；歌曲结果使用扣除网格水平内边距后再计算的自适应多列 `LazyVerticalGrid`（最小列宽约 280dp，按视觉顺序排列）；歌手/文件夹分组列表保持单列以保留长路径/名可读性；TV 与触摸均保留 `PAGE_SIZE` 分页。触摸宽屏搜索时在单行 44dp 顶栏合并返回、搜索框与模式标签，并在 IME 弹出时隐藏分页栏保证网格首行可见。
- 歌词字号（`24..72sp`，默认 `36sp`）、字体家族（黑体/衬线/等宽）和翻译开关可在「设置」或演唱页快捷面板即时调节并持久化，不再提供模板编辑器或侧栏模板页签。
- 设置页采用「立即保存 + Toast/标题自动保存提示」，不使用无意义的草稿/保存弹窗。
- 手机网页使用原生 HTML/CSS/JS，缓冲时显示格式化下载速率（`KB/s` 或 `MB/s`）；支持安全区、16px 输入、44px 控件、hover 指针门控和 reduced-motion。

## 模拟器
- `ktdbg`：Pixel 7 API 35（1080×2400@420dpi），用于横屏触控与 IME/网格/KTV 侧封面复验。
  - `adb shell input swipe` 起点要避开系统手势区（`x<200`）和底栏按钮行（`y≥900`），否则会被当成点击或按钮按下；点歌网格是 `LazyVerticalGrid`，起滑点要在网格内；连续帧动画下 `uiautomator dump` 可能阻塞，截屏取证优先用 `screencap`。
  - a11y 里列表已滚到底时再上滑不会移动，可反向滑动（`y300→800`）把内容拉回中部。
- `phonetics_tv`：1920×1080@320dpi（1080p）。
- `phonetics_tv4k`：物理 3840×2160@320dpi，镜像 `android-34/android-tv/arm64-v8a`。TV 框架 overlay 将应用窗口限制为 1920×1080（`maxUiWidth`），`wm size 3840x2160` 无效。该 AVD 用户数据里残留 `wm density 640` 覆盖，会让应用只剩 480×270dp；验证前先 `adb shell wm density reset`。
- 启动（不改 AVD 盘）：`emulator -avd phonetics_tv4k -read-only -no-snapshot -no-boot-anim`；验证用 `adb shell input keyevent KEYCODE_DPAD_*` + `screencap`。
- 模拟器 gfxinfo 帧耗时不可代表真机（系统 Launcher 同样大面积掉帧），性能结论须在真机测量。
- 取证工具：`Read` 工具读 PNG/JPEG 只会返回 base64 数据流、无法辨图；像素核验统一 `ffmpeg -v error -i x.png -f rawvideo -pix_fmt rgb24 -` + `/usr/bin/python3`（系统 3.9.6 自带 numpy，**不要加 `-I`**，否则找不到 site-packages）。
- 造样例音轨：ffmpeg 写出的是 ID3v2.4，帧尺寸为 syncsafe；往标签追加 `USLT`（歌词）/`APIC` 时必须沿用源版本字节与对应尺寸编码，否则应用 `TagReader` 读不到。推入后先 `adb shell content call --uri content://media --method scan_volume --arg external_primary`，再到「数据源 →重新扫描」让曲库更新。
- 触屏右上配对二维码只在 LAN 已启动且无控制浮层时出现；退出应用进程后 LAN 不会自动恢复（「自动启动」关闭时），复验前需回「手机点歌」重新开启。
