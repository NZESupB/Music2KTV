# 手机点歌接口面（LanActions 分发）

认证：除静态资源外全部要求 `Authorization: Bearer <token>`；错误统一 `{"error":"<中文文案>"}`。

## 接口表

| 方法 | 路径 | 参数 | 说明 |
| --- | --- | --- | --- |
| GET | `/api/songs` | `q`（≤100 字符）、`limit`、`offset` | 返回数组：`id/title/artist/durationMs/format/hasLyrics/source` |
| GET | `/api/queue` | – | 数组：`id/songId/title/artist/singer` |
| POST | `/api/queue` | body `{songId, singer?}` | 返回 `{position}`；`songId` 不存在 → 404“歌曲已不存在”；`singer` 截断 24 字符 |
| GET | `/api/state` | – | `queueId/title/artist/playing/buffering/bufferingBytesPerSec/positionMs/durationMs/vocalCut/error/lyricOffsetMs` |
| POST | `/api/queue/{id}/top` | – | 置顶 |
| DELETE | `/api/queue/{id}` | – | 从队列移除 |
| POST | `/api/control/{action}` | 视 action | `play` / `pause` / `next` / `restart` / `seek`(`deltaMs` 夹取 ±30_000) / `vocal`(`enabled` 缺省取反) / `lyrics-next` / `lyrics-refresh` / `offset`(`deltaMs` 夹取 ±1_000) |
| GET | `/api/sources` | – | `sources[]` + `volumes[]`（`name/path`，不含密码） |
| POST | `/api/sources` | `{name,type,url|host+port+share|path,username,password,domain}` | 先连接测试 `sources.openFs(config).use { it.list("") }` 通过才 `add` 并触发扫描 |
| POST | `/api/sources/{id}/scan` | – | 触发重扫 |

`bufferingBytesPerSec` 说明：整数 bytes/s（可为 `null`），仅在活跃远程源（WebDAV / SMB）处于真实缓冲且已确认最近有效网络下载速率时返回正整数；未缓冲、本地源、首个阻塞块尚未返回前、超过停滞阈值或 seek / 暂停 / 切歌 / 报错后返回 `null`。`CachedSource` 内存缓存命中不触发远程读取观测，不会产生新样本或重置已有速率窗口，已发布速率按常规发布节拍与停滞超时规则保持或失效。

## 参数校验规则（服务器侧）

- 名称：`trim().take(80)`，非空。
- WebDAV URL：`URI(url)` 后要求 `scheme in listOf("http","https")`、`host` 非空、`userInfo == null`、`fragment == null`（凭据只走用户名/密码字段）。
- SMB：`host` 非空且不含 `/`、`share` 非空且不含 `/`、`port in 1..65535`（缺省 445）。
- 本地：`File(path).canonicalPath` 后必须落在 `volumes()` 返回的某个卷根内（`root == vol.path || root.startsWith(vol.path.trimEnd('/') + "/")`）。

## 搜索实现要点

`Library.search(query, limit = 200, offset = 0)` 同时传 `normalizeQuery(query)`（拼音首字母前缀，保留已有行为）与 `query.trim().take(100)`（原文），边界在库层夹取：`limit.coerceIn(1, 200)`、`offset.coerceAtLeast(0)`。

DAO 的 SQL 分支：

- 文本命中：`instr(lower(s.title), lower(:text)) > 0`，或对 `COALESCE(s.artist, '')` 同样处理；
- 首字母命中：`:prefix != '' AND (titleInitials LIKE :prefix || '%' OR artistInitials LIKE :prefix || '%' OR titleInitials LIKE '%' || :prefix || '%')`；
- 空查询必须返回全部：条件整体用 `:text = '' OR (...)` 包住，否则手机端首次打开列表为空；
- 分页：`LIMIT :limit OFFSET :offset`，排序前缀命中优先。

## 手机端资源

`/` → `index.html`，`/app.js`，`/style.css`，均从 `context.assets.open("phone/$name")` 读。静态资源不需要 token；接口一律需要。页面每 2 秒轮询 `/api/queue` 与 `/api/state`，控制按钮走 `POST /api/control/*`。
