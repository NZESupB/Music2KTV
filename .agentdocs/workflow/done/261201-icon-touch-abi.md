# 261201 图标重制、手机触屏支持与 ABI 拆分

## 目标

1. 应用图标改为霓虹玻璃 KTV 风格，并补齐 TV banner。
2. 手机横屏触屏可用（全量触控）；TV 遥控器交互与视觉保持不变。
3. 产出 armv8 / armv7 两个 APK，CI 校验与 GitHub Release 同步按 ABI 拆分。

## 已确认事实（含 file:line）

- 图标资源此前只有占位：`AndroidManifest.xml:36-37` 中 `android:banner` 与 `android:icon` 都指向 `@drawable/tv_banner`。
- 圆角玻璃砖原图、模糊背景、TV banner 已生成并落入仓库 `app/src/main/res/`（清单见 A 节）；占位 `app/src/main/res/drawable/tv_banner.xml` 已删除。
- 全 app 唯一的可点基元是 `GlassSurface`（`app/src/main/java/com/music2ktv/ui/glass/GlassComponents.kt`），内部使用 tv-material 1.1.0 `Surface(onClick)`；该 Surface 只响应 D-pad 焦点/按键，没有指针点击处理，因此当前手机触屏无法触发任何按钮。
- `CapsuleButton` 高度 32dp（`ui/components/Components.kt`），导航栏 item 高 36dp（`ui/AppShell.kt`），键位区宽 236dp（`ui/screens/PickerScreen.kt`），KTV 信息列固定 260dp（`ui/screens/KtvScreen.kt:206`），均按 TV 尺寸设计。
- `PickerScreen.kt:84-91` 搜索框是只读 `GlassPanel`，手机无法输入；`MainViewModel` 只有 `typeKey/deleteKey/clearQuery`，没有整串写入接口。
- KTV 进度线目前只是 Canvas 绘制（`KtvScreen.kt:264-268`），无任何输入；`PlaybackEngine.kt:134` 只有 `seekBy`，没有绝对 seek。
- `MainActivity` 未调用 `enableEdgeToEdge()`，页面无系统栏/刘海 Insets 处理。
- Manifest 已锁定 `android:screenOrientation="landscape"`（`AndroidManifest.xml:44`），手机即横屏运行，无需新增方向配置。
- ABI：`app/build.gradle.kts:30-32` 的 `ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }` 只保留两个架构；现有 debug/release 产物 `unzip -l` 的 `lib/` 下也只有这两个目录，FFmpeg AAR 内同样没有把 x86/x86_64 打进包。两个值即目标 armv8 / armv7（具体名称以构建产物为准），不需要再补模拟器 ABI。
- CI：签名校验与 Release 发布都只取第一个 APK（`.github/workflows/android-build.yml:77`、`:100`），ABI 拆分后必须改为遍历。
- 当前无 `splits` 配置；`versionCode = 1`、`versionName = "0.1.0"`。

## 待实证（实施时确认，不要当成既定结论）

- tv-material `Surface(onClick)` 的触摸缺陷以运行时点击测试为准；若 `pointerInput` 修复后仍有个别组件不响应，再按组件排查。
- `splits.abi` 与现有 `ndk.abiFilters` 并存是否触发 AGP 警告/冲突：以 `./gradlew :app:assembleDebug` 实际输出为准；若冲突，删除 `abiFilters`，只保留 `splits.abi.include`（集合等价）。

## A. 图标

### 资产清单（已入库 app/src/main/res/）

| 路径 | 尺寸 | 用途 |
| --- | --- | --- |
| `mipmap-anydpi-v26/ic_launcher.xml`、`ic_launcher_round.xml` | XML | Adaptive icon，引用下列前景/背景 |
| `mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher_foreground.png` | 108/162/216/324/432 | 透明前景：玻璃砖居中，内容 66dp（264/432），落在 72dp 安全区内 |
| 同上 `ic_launcher_background.png` | 同上 | 模糊并压暗的原图背景 |
| 同上 `ic_launcher.png` | 48/72/96/144/192 | 旧版方形图标（暗底 + 光晕 + 玻璃砖） |
| 同上 `ic_launcher_round.png` | 同上 | 旧版圆形图标（同构图圆形裁切） |
| `drawable-xhdpi/tv_banner.png` | 320×180 | TV banner（xhdpi 基准 320×180dp 的 2 倍图）：左侧图标 + Music2KTV 字标 + 渐变下划线 + 副标题 |

### Manifest 接线

`AndroidManifest.xml:36-37` 改为：

```xml
android:banner="@drawable/tv_banner"
android:icon="@mipmap/ic_launcher"
android:roundIcon="@mipmap/ic_launcher_round"
```

注意：

- `android:banner` 继续指向 `@drawable/tv_banner`；该资源现在由 `drawable-xhdpi/tv_banner.png` 提供，不要再恢复同名 XML（同限定资源重名会冲突）。
- 不要为图标新增 gradle 配置；`mipmap-anydpi-v26` 之外由各密度 PNG 兜底 minSdk 24。
- 构建后确认资源链接与 launcher 显示；TV 上应看到 banner，手机上应看到自适应/圆形图标。

## B. 手机触屏支持（横屏优先 + 全量触控）

### B1. 触屏判定

新增 CompositionLocal（建议放 `ui/glass/GlassComponents.kt` 同目录，或 `ui/LocalIsTouch.kt`）：

```kotlin
val LocalIsTouch = staticCompositionLocalOf { false }
```

在 `MainActivity` 的 `setContent` 或 `AppShell` 顶层注入：

```kotlin
val pm = LocalContext.current.packageManager
val isTouch = pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) &&
    !pm.hasSystemFeature("android.software.leanback")
CompositionLocalProvider(LocalIsTouch provides isTouch) { AppShell() }
```

- `FEATURE_LEANBACK` 常量 API 26 才有，minSdk 24，用字符串字面量 `"android.software.leanback"`。
- 带触摸屏的 TV/盒子仍走 TV 分支（leanback 优先）。

### B2. 核心：GlassSurface 支持指针点击

文件：`app/src/main/java/com/music2ktv/ui/glass/GlassComponents.kt`

- 保持 `Surface(onClick = onClick, ...)` 与现有 tv-material 样式参数不变。
- 触摸时给外层 Modifier 追加 `pointerInput` + `detectTapGestures`：
  - `onPress`：本地 `pressed = true`，`tryAwaitRelease()` 后复位；
  - `onTap`：调用 `onClick()`。
- 按下反馈用本地 `pressed` 状态驱动 `graphicsLayer` 缩放到 `0.98f`，不要向 tv-material 的 `interactionSource` emit `PressInteraction`（其 indication 只跟随焦点，外部写入不可控）。
- 焦点视觉（`focusedScale = 1.06f`、2dp 边框、洋红辉光）只在 `!isTouch` 时启用：触摸分支传 `focusedScale = 1f`，border/glow 传空值（按 1.1.0 API 选择 `null` 或等价参数）。D-pad 行为与 TV 视觉不变。
- 不要改用 `Modifier.clickable`：会引入第二套 ripple 与焦点语义，和 Surface 重复。
- 该修复覆盖全部 `GlassSurface` 使用点（按钮、列表行、导航项、对话框按钮），是触控可用性的地基。

### B3. 尺寸、焦点与 Insets

- `CapsuleButton`：TV 保持 32dp；触摸 44dp 高、水平内边距 18dp。所有调用点自动受益。
- `NavRail`（`ui/AppShell.kt`）：TV 保持 132dp 宽、36dp item；触摸 96dp 宽、44dp item，Column 增加 `verticalScroll`，防止小屏高度溢出。
- `rememberFocusOn`（`ui/components/Components.kt`）：触摸时不主动 `requestFocus`，避免手机一进页面就出现焦点框/放大；D-pad 仍可自行移动焦点。
- `MainActivity`：调用 `enableEdgeToEdge()`（activity 1.12.4 已具备）。
- `AppShell` 根容器：
  - 触摸：`Modifier.windowInsetsPadding(WindowInsets.safeDrawing).imePadding()`，外边距 12dp；
  - TV：保持现有 `horizontal = 48.dp, vertical = 27.dp`。
- 触摸目标：所有可点元素 ≥44dp；KTV 进度条热区高度 ≥24dp 且横向全宽。
- Manifest 已锁定横屏，不新增方向逻辑。

### B4. KTV 页（`ui/screens/KtvScreen.kt`）

1. 背景点击（只包 Canvas/歌词等背景区域，不要覆盖底部栏与浮层，避免吞掉子元素 tap）：
   - tap：`NONE → CONTROLS`；`CONTROLS/QUICK → NONE`；`EXIT` 不因背景 tap 关闭。
   - long press：`NONE → QUICK`，对齐遥控长按 OK。
2. 进度条（当前 264-268 行 Canvas 无输入）：
   - 外层加透明热区 `Modifier.height(24.dp).pointerInput`；tap 按 x/宽度映射到 `durationMs` 并 seek。
   - 拖动使用 `detectHorizontalDragGestures`：拖动期间用本地 `dragProgress` 覆盖显示，不要直接依赖每 100ms 轮询的 `positionMs`（会与拖动互相覆盖）；松手提交 seek。
   - `PlaybackEngine` 新增 `fun seekTo(positionMs: Long)`（coerce 到 `0..durationMs`），`seekBy(delta)` 改为 `seekTo(currentPosition + delta)`。
3. 信息列（206 行固定 260dp）：触摸时隐藏，歌词区占满；TV 不变。
4. BackHandler（93-95 行）：任意浮层 → `NONE`；无浮层时再显示 `EXIT`；系统返回在 KTV 页仍被拦截，不直接退出。确认 `EXIT` 浮层按钮点击行为不变。
5. 所有浮层与底栏按钮经 B2 修复后自动可点；QR 位置不动。

### B5. Picker 页（`ui/screens/PickerScreen.kt`）

1. 搜索框（84-91 行只读 GlassPanel）：触摸时改为真实 `BasicTextField`：
   - `KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = Done, capitalization = KeyboardCapitalization.Characters)`；
   - tap 聚焦并 `keyboardController.show()`（根已 `imePadding`）；
   - 文本经新增的 `MainViewModel.setQuery(text)` 写入。
2. `MainViewModel.setQuery`：与 `typeKey` 共用同一规范化路径（大写、仅保留字母/数字/空格、`MAX_QUERY` 截断），不要另写一套过滤逻辑。现有键盘 `typeKey/deleteKey/clearQuery` 保持。
3. 键位列（宽 236dp）触摸时隐藏，结果列表占满宽度；TV 不变。
4. 结果/分组列表与分页按钮经 B2 自动可点、可滚；系统返回仍由 AppShell 处理（回 HOME）。

### B6. 其他页面

- `TemplateEditorScreen.kt` 属性行（296-320 行）：TV 保留整行 `GlassSurface` 点击 +1、左右键 ±1；触摸改为 `GlassPanel` 行 + 两个 44dp `CapsuleButton`（−/+），不再依赖整行点击，避免嵌套可点竞争；行高触摸 ≥44dp。
- `GlassTextField`（`ui/components/Components.kt`）：触摸时高度 44dp；点击进入编辑后调用 `keyboardController.show()`（当前只有 `focusRequester`，不会主动弹 IME）；TV 行为不变。
- DataSource / Settings / Queue / Phone / Microphone / Home：逐一确认可点元素均为 `GlassSurface` / `CapsuleButton` / `GlassTextField`（若是则自动获得触控）；发现自绘可点区域（Canvas、`.clickable` Box 等）逐项补 `pointerInput`。
- `LazyColumn` 触摸滚动本身已可用，不额外处理。

### B7. 明确不做

- 不做竖屏布局（Manifest 锁定 landscape）。
- 不改 TV 视觉、D-pad 键位与焦点顺序。
- 不引入 Material3 或 tv-material 之外的组件体系。
- 不重写页面导航与业务流程。

## C. ABI 拆分

### C1. Gradle 配置

`app/build.gradle.kts` 增加：

```kotlin
splits {
    abi {
        isEnable = true
        reset()
        include("arm64-v8a", "armeabi-v7a")
        isUniversalApk = false
    }
}
```

- 与现有 `ndk.abiFilters` 并存；若 AGP 报冲突/警告，删除 `abiFilters`，只保留 `splits.abi.include`（最终集合等价）。
- `versionCode/versionName` 不变；两个 APK 包名相同，不能同机共存。
- 产物：`app/build/outputs/apk/{debug,release}/app-<abi>-{debug,release}.apk`，每个 APK 只含对应 `lib/<abi>/`，用 `unzip -l` 校验。

### C2. CI（`.github/workflows/android-build.yml`）

1. 签名校验（73-80 行）：去掉 `head -1`，遍历 `app/build/outputs/apk/release/*.apk` 逐个 `apksigner verify --print-certs`。
2. 发布（90-112 行）：遍历全部 release APK，从文件名提取 ABI（`app-<abi>-release.apk` → `<abi>`），复制为 `Music2KTV-<tag>-<abi>.apk`，一次 `gh release create/upload` 带上全部资产；上传循环前校验产物数必须为 2，否则报错退出，防止未来 ABI 变化静默少传。
3. Artifact 上传已是 `*.apk` 通配，无需改；`if-no-files-found: error` 保留。

### C3. 文档更新

- `.agentdocs/index.md` 第 23 行发布记忆改为：Release 按 ABI 上传 `Music2KTV-<tag>-<abi>.apk`（两个 APK）。
- `README.md` 的 APK 路径改为按 ABI 的两个产物（以实际构建输出名为准，不要手写猜测），补一句“按电视/盒子 CPU 架构选择 APK”。

## 实施阶段与 TODO

- [x] Phase 1 图标：Manifest 接线；构建后确认资源链接、TV banner 与手机图标显示。（前景 264×264 居中于 432 画布、banner 320×180；Pixel 7 应用抽屉目视为圆形图标主体完整，TV launcher banner 展示待实机确认）
- [x] Phase 2 触控基础设施：`LocalIsTouch`、`GlassSurface` 指针点击、`CapsuleButton`/导航栏尺寸、Insets、`rememberFocusOn`。
- [x] Phase 3 页面适配：KTV 背景手势/进度条 seek、Picker IME 搜索、TemplateEditor −/+、其余页面排查；新增 `MainViewModel.setQuery`、`PlaybackEngine.seekTo`。
- [x] Phase 4 ABI：`splits` 配置、CI 遍历签名/上传/命名、README 与 index 发布记忆更新。
- [x] Phase 5 验证：门禁全绿、ABI 产物与触控/IME 流程已在本机模拟器复验；剩余实体设备与真实 Actions 签发的边界见文末「验证状态」。

## 验证清单

必跑（项目根目录）：

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
./gradlew ktlintCheck lint testDebugUnitTest :engine:test assembleDebug
```

- `assembleDebug` 必须产出两个 ABI APK；分别 `unzip -l` 确认只含一个 `lib/<abi>/`。
- `:app:assembleRelease`（无 keystore 时为 unsigned）同样两个产物；本地若配置了 keystore，逐个校验签名。
- 触摸（真机或模拟器）：
  - 侧栏 tap 切换页面；列表拖动滚动、点行进入；
  - KTV：tap 显示控制、拖动进度条 seek、暂停/切歌/原唱开关可点、返回键逐层关闭浮层；
  - Picker：tap 搜索框弹 IME、输入规范化、点结果/翻页；
  - 模板编辑 −/+；
  - 各设置页按钮与文本输入。
- TV 回归（模拟器 D-pad 或真机）：焦点移动、OK、MENU、CHANNEL_UP/NEXT、左右 seek、返回；布局与改动前一致。
- 图标：TV launcher 显示 banner；手机 launcher 显示自适应/圆形图标。
- CI 无法本地整跑：本地用同样的 shell 遍历逻辑演练多 APK 签名校验与按 ABI 命名，确认无 `head -1` 残留。

## 验证状态（2026-12-02）

已实测通过：

- `./gradlew ktlintCheck lint testDebugUnitTest :engine:test assembleDebug` 全绿（engine 74 / data 42 / app 4 项，0 失败）。
- Release 无 keystore 产出恰好两个包：`app-arm64-v8a-release-unsigned.apk`、`app-armeabi-v7a-release-unsigned.apk`，各自 `lib/` 只含本 ABI。
- 手机横屏模拟器（Pixel 7 API 35）：侧栏 tap 切页、搜索框 IME 弹出且输入框/光标不被遮挡、列表点选、KTV 控制层与长按快捷设置、纯文本歌词上下滑动翻行、进度条 tap/拖动 seek、跨曲目切换后拖动不再误 seek。
- 图标：五档前景 PNG 非透明区域均为 264×264 居中；Pixel 7 应用抽屉中圆形图标主体完整。
- 真实 GitHub Actions（run 46792880125，tag `v0.1.0`）：`Verify ABI splits` 校验两个包的文件名/包内 `lib/<abi>/`/集合，`Verify APK signature` 对两个包分别 `apksigner verify --print-certs` 通过（证书 SHA-256 `864928ad…75eee7`），`Publish GitHub Release` 成功。下载回验：两个资产各只含本 ABI，`aapt2 dump badging` 显示 `versionCode=2`、`versionName=0.1.0`，Manifest 的 `banner`/`roundIcon` 均已接线。

仍未在真实环境验证（不要当成已通过）：

- P3-1 的自然切歌瞬时松手竞态（`queueId` 变化与拖动状态提交的交错）只做了代码层收敛，未做实时压测。
- TV 模拟器/真机的 `320×180` banner 实际展示与 D-pad 布局回归（本地未起 TV 实例）。

## 关键约束

- 未使用 `LocalIsTouch` 分支的改动不得改变 TV 现有行为。
- 禁止 `Modifier.clickable`；禁止向 tv-material `interactionSource` emit 交互事件。
- 只改本任务相关文件；`proguard-rules.pro`、签名配置、lint/ktlint 配置保持不动。
- 发布：v0.1.0 已按用户决定重新发布（`versionCode` 升为 2，删除旧 Release/tag 后重建），后续同版本号重发也需提升 `versionCode` 才能覆盖安装。
