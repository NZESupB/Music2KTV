---
name: androidtv-emulator-display-probe
description: 在 Android TV 模拟器上探测真实渲染分辨率/密度并用截图验证 Compose 布局时使用。
tags: ["androidtv", "emulator", "自习"]
---

# Android TV 模拟器显示参数探测与截图验证

本技能解决“界面到底渲染在多少像素 / 多少 dp 上”这个问题：先用 WindowManager 探针拿到 `base=`/`cur=`，再决定要不要改 `wm size` / `wm density`，最后用 `screencap` 截图逐屏核对 Compose 布局。
它**不做**性能剖析（模拟器 gfxinfo 数字不可用），**不替代**真机验收，也**不改** AVD 配置或系统镜像（只动本次运行期 override）。

## 何时使用 (When to Use)

触发场景：

- “4K 电视上布局没有变大 / 字体还是那么小 / 卡片挤成一团”
- “`wm size 3840x2160` 之后 `Override size` 还是 1920x1080”
- “`wm size reset` 不生效，重启又回 1080p”
- “怎么确认截图真的是 4K”
- “模拟器上 100% janky，要不要先优化性能”
- “改完布局怎么在 TV 上用遥控逐屏验收”

不要用：

- 需要真机 GPU 性能剖析（模拟器渲染管线不可信）；
- 需要永久修改 AVD / 系统镜像里的显示配置；
- 只是 Compose 状态、导航或业务逻辑 bug；
- 只需要单元测试，不需要视觉验收。

## 工作流程 (Procedure)

1. 固定设备序列号，后面所有命令都用它：`D="adb -s emulator-5554"`。

2. 尝试改分辨率与密度：
   `$D shell wm size 3840x2160 && $D shell wm density 640`

3. 立刻回读，不要相信“设置成功”：
   `$D shell wm size; $D shell wm density`
   典型输出 `Physical size: 3840x2160` / `Override size: 1920x1080` / `Physical density: 320` / `Override density: 640`。

4. 真正可信的探针是 WindowManager，不是 `wm size`：
   `$D shell dumpsys window displays | grep -E "init=|cur=|app=|mMaxUi" | head -5`
   输出形如 `init=3840x2160 640dpi mMinSizeOfResizeableTaskDp=220 base=1920x1080 640dpi cur=1920x1080 app=1920x1080 rng=1080x1080-1920x1920`。
   判断规则：只看 `base=` / `cur=` / `app=`，它们才是应用拿到的坐标系；出现 `base=1920x1080` 就说明被上限压回，`wm size` 的数字无效。

5. 定位“上限”来源（Android TV 镜像几乎必然命中）：
   `$D shell '%s'` 不支持时直接：
   `$D shell 'grep -l maxUiWidth /product/overlay/*.apk /vendor/overlay/*.apk 2>/dev/null'`
   → `/product/overlay/TvFrameworkOverlay.apk`；配合 `$D shell cmd overlay list android` 可见 `[x] com.android.tv.overlay.framework`、`[x] com.android.tv.overlay.tvconfig` 已启用。
   结论：TV framework 把 UI 最大宽度锁在 1920px，`wm size` 再大也只按 1080p 渲染。

6. 清理残留的持久设置（很可能失败，见陷阱）：
   `$D shell settings delete global display_size_forced` → `Deleted 1 rows`
   `$D shell settings get global display_size_forced` → 常又返回 `1920,1080`。

7. 把密度回到物理值，让 dp 宽度回到正常：
   `$D shell wm density reset` → `Physical density: 320`，随后探针变 `base=1920x1080 320dpi`。
   换算：1920px ÷ 320dpi ≈ 960dp 宽；被改成 640dpi 时只有 480dp，同一份布局会挤爆。
   若模拟器尚未启动，先列已有 AVD：`emulator -list-avds`；本机已存在 4K TV AVD `phonetics_tv4k`（物理 3840×2160@320dpi，镜像 `android-34/android-tv/arm64-v8a`），不要为验证再下载镜像。该 AVD 属于别的项目，用只读方式起（不改 AVD 盘）：`emulator -avd phonetics_tv4k -read-only -no-snapshot -no-boot-anim`。

8. 重启应用再截图：
   `$D shell am force-stop com.music2ktv; $D shell am start -W -n com.music2ktv/.MainActivity | grep -E "Status|TotalTime"`
   → `Status: ok`、`TotalTime: 1020`。

9. 用 `exec-out` 直出 PNG（不要用 `shell screencap -p >`）：
   `$D exec-out screencap -p > $PI_SCRATCH_DIR/<name>.png`

10. 用 `file` 核对真实像素，而不是想当然：
    `file $PI_SCRATCH_DIR/<name>.png` → `PNG image data, 1920 x 1080, 8-bit/color RGBA, non-interlaced`。

11. 用遥控走焦点逐屏取证：
    `$D shell input keyevent KEYCODE_DPAD_DOWN`，然后 `for i in 1 2 3 4 5 6; do $D shell input keyevent KEYCODE_DPAD_RIGHT; sleep 0.4; done`，每次按键之间 `sleep 0.4~1` 再截图。

12. 多张截图写成一个 `shots.html`，用 BrowserPreview 打开后靠浏览器截图/`window.scrollTo(0, document.body.scrollHeight)` 滚动核对；大图不要直接读入上下文。

13. 布局修正用 macOS 就地替换批量改（必须有空串参数）：
    `sed -i '' -e 's/fillMaxWidth().height(110.dp).focusRequester(heroFocus)/fillMaxWidth().height(128.dp).focusRequester(heroFocus)/' -e 's/Text("🎤 Music2KTV"/Text("Music2KTV"/' $F`
    构建输出必须含 `BUILD SUCCESSFUL`，安装/启动输出 `Status: ok`，然后重跑第 8–11 步。

探测命令与原始输出对照表见 `references/display-probes.md`。

## 陷阱 (Pitfalls)

- **把 `Override size: 1920x1080` 当失败信息**：它不是报错，是 maxUiWidth 天花板。判断依据永远是 `dumpsys window displays` 的 `base=`。
- **`wm size reset` 以为清干净**：它只清 override，`settings get global display_size_forced` 仍是 `1920,1080`，会被重新应用；`settings delete ...` 返回 `Deleted 1 rows` 也不代表生效。
- **`init=` 和 `base=` 混淆**：`init=3840x2160 640dpi` 与 `base=1920x1080 320dpi` 同时出现是正常的（物理面板 vs 应用坐标），报告问题时贴错一行会误导结论。
- **dp 换算错十倍**：`wm density 640` 后 1920px 只有 480dp，却仍按 960dp 设计宽度排版，表现为文字截断、侧栏折行。
- **拿 640dpi 的截图验收“更清晰”**：那是 dp 缩水后的放大，不是布局正确。
- **固定高度卡片裁掉第三行**：`fillMaxWidth().height(110.dp)` 装不下 label + title + 副标题，需要涨到 `128.dp`；侧栏 `Text("🎤 Music2KTV")` 在窄宽度折成两行，去掉 emoji 改 `Text("Music2KTV")`。
- **信 gfxinfo 的 jank**：模拟器上出现 `Total frames rendered: 34` / `Janky frames: 34 (100.00%)` / `50th gpu percentile: 4950ms`，是软件渲染产物，不能据此改性能或加缓存。
- **`adb shell screencap -p > f.png`**：shell 转发会插入 CRLF 破坏 PNG，必须 `exec-out`。
- **`sed -i` 漏参数**：macOS 必须写 `sed -i '' -e ...`，否则把后缀当参数、文件被改名。
- **只读启动时 `wm density reset` 不持久**：`-read-only` 的 AVD 每次重启都回到镜像里存的密度。本机 `phonetics_tv4k` 就残留 640dpi，直接装应用只有 480×270dp、界面挤成一团；每次截图前必须先 `$D shell wm density reset` 再 `am force-stop` + `am start` 重开应用。要让重置落盘必须不带 `-read-only` 启动（但这会改别人的 AVD，默认不做）。
- **把 `wm density 640` 当“开启 4K 高清”**：它只把 dp 缩小一半，`base=` 仍是 1920×1080，诊断完立刻 reset，否则后续所有截图都不可比。

## 验证 (Verification)

以下三条同时成立才算布局在正确坐标系上验收通过：

1. `adb -s emulator-5554 shell wm density` 输出 `Physical density: 320`（无 `Override density` 残留）。
2. `dumpsys window displays | grep -E "init="` 输出同时含 `init=3840x2160 640dpi` 与 `base=1920x1080 320dpi`。
3. `file $PI_SCRATCH_DIR/<name>.png` 输出 `PNG image data, 1920 x 1080`，且截图中焦点卡第三行完整、侧栏标题为单行。
