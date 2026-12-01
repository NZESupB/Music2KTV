# PR 评审遗留问题（v0.1.0 首次提交前）

## 背景
2026-12-01 对 v0.1.0 首次提交做 PR 评审。随该提交修复的两项：
- WebDAV 207 中被拒绝的子项不再被丢弃，改以 `FsEntry.accessible = false` 返回，扫描器保留该位置本身及其下的歌曲（`WebDavFs.parseMultistatus`、`LibraryScanner`，data 单测覆盖）。
- 模板图片的 http(s) 地址无法解析时，`ArtworkRepository` 抛 `IOException`，背景处显示读取失败，渲染协程不再崩溃（仅编译与静态检查，无单测）。

## 决策
- 保存/导入模板时不额外校验图片地址语法。原因：`TemplateRepository.all` 每次加载都会对已存模板重新执行 `TemplateCodec.decode`（含 validate），收紧规则会让已存模板加载失败；编辑页又实时预览草稿，只有读取端处理才能避免崩溃。无效地址与不可达地址一样，在背景处显示错误。

## 待处理
- [ ] P1 手机端添加 WebDAV/SMB 时，NAS 密码与配对 Token 经局域网 HTTP 明文传输（`LanController.kt` 生成 http 地址，`app/src/main/assets/phone/app.js` 提交数据源）。方案待定：电视端本地输入凭据、手机端只保留点歌权限，或改用加密通道。
- [ ] P2 导出的 MediaSession 未限制可连接的控制器（`PlaybackService.kt`）。
- [ ] P2 LAN 服务的并发上限设在 `serve()` 内，没有限制连接数与线程数（`LanHttpServer.kt`）。
- [ ] P2 WebDAV 地址里的 userinfo 与查询参数未经密码加密，直接保存与显示（`SourcesScreen.kt`、`SourceRepository.kt`）。
- [ ] P2 WebDAV 未返回 getcontentlength 时 size 为 -1，扫描入库后播放一打开就失败（`WebDavFs.kt`、`SourceDataSource.kt`）。
- [ ] 文档：README 写的是“进入音乐目录”，但电视端选卷后直接以卷根扫描（`SourcesScreen.kt`）。

## 验证状态
- 修复时 `adb devices` 为空，两项修复只有 JVM 单测与构建门禁，没有在设备上复现与回归。
