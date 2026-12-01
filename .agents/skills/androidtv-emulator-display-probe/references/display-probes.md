# 探测命令 → 原始输出 → 含义

设备：`D="adb -s emulator-5554"`（Android TV AVD，物理面板 3840x2160）。

| 步骤 | 命令 | 本次实际输出 | 含义 |
| --- | --- | --- | --- |
| 改分辨率+密度 | `$D shell wm size 3840x2160 && $D shell wm density 640` | `Physical size: 3840x2160` / `Override size: 1920x1080` / `Physical density: 320` / `Override density: 640` | override 被压回 1080p，密度改动生效 |
| 显示堆栈 | `$D shell dumpsys display \| grep -E "mOverrideDisplayInfo" \| grep -oE "real [0-9]+ x [0-9]+\|density [0-9]+" \| head -2` | `real 1920 x 1080` / `density 640` | 确认实际渲染面为 1080p |
| 清持久设置 | `$D shell settings delete global display_size_forced` | `Deleted 1 rows` | 看似成功 |
| 回读 | `$D shell settings get global display_size_forced` | `1920,1080` | 又被写回，删除无效 |
| 反复 reset | `$D shell wm size 3839x2160; $D shell wm size reset` | `Physical size: 3840x2160` / `Override size: 1920x1080` | reset 清不掉天花板 |
| WindowManager 探针 | `$D shell dumpsys window displays \| grep -E "init=\|cur=\|app=\|mMaxUi" \| head -5` | `init=3840x2160 640dpi mMinSizeOfResizeableTaskDp=220 base=1920x1080 640dpi cur=1920x1080 app=1920x1080 rng=1080x1080-1920x1920` | `base=` 才是应用坐标 |
| 找上限来源 | `$D shell 'grep -l maxUiWidth /product/overlay/*.apk /vendor/overlay/*.apk 2>/dev/null'` | `/product/overlay/TvFrameworkOverlay.apk` | config_maxUiWidth=1920 由该 RRO 提供 |
| 已启用 overlay | `$D shell cmd overlay list android` | `[x] com.android.tv.overlay.framework`、`[x] com.android.tv.overlay.tvconfig`、`[ ] com.android.internal.emulation.pixel_7_pro` | TV 框架 overlay 生效 |
| 支持模式 | `$D shell dumpsys display \| grep -oE "supportedModes \[[^]]*\]" \| head -2` | `supportedModes [{id=1, width=3840, height=2160, fps=60.000004, alternativeRefreshRates=[]` | 面板支持 4K，限制在框架层 |
| 密度复位 | `$D shell wm density reset` | `Physical density: 320` / `init=3840x2160 640dpi ... base=1920x1080 320dpi` | dp 宽度回到 ≈960dp |
| 截图 | `$D exec-out screencap -p > $PI_SCRATCH_DIR/s4k_320_focus_card.png` | `PNG image data, 1920 x 1080, 8-bit/color RGBA, non-interlaced` | 断言截图真实像素 |
| 帧统计 | `dumpsys gfxinfo com.music2ktv`（节选） | `Total frames rendered: 34` / `Janky frames: 34 (100.00%)` / `50th gpu percentile: 4950ms` | 软件渲染产物，不可用于性能结论 |

## 决策规则

- 1920px 宽的 UI 在 320dpi 下是 960dp，在 640dpi 下是 480dp：**先算 dp 再谈布局**。
- 只要 `base=` 是 1920x1080，就不要在 4K 上做“像素级”结论；要么接受 1080p 上限，要么改 RRO / 换不支持 maxUiWidth 的镜像。
- `wm size` / `wm density` 属于运行期 override，配合 `-read-only` 启动的 AVD 不会写脏镜像；`settings global display_size_forced` 会持久化，收工前要复查。
