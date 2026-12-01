---
name: android-github-release-apk-verification
description: 用 GitHub Actions 打包发布 Android APK 并核验版本号、签名与产物内容时使用。
tags: ["android", "release", "ci", "自习"]
---

# Android 应用 GitHub CI 发版与 APK 产物核验

本技能覆盖“从本地未提交改动到 GitHub Release 挂上签名 APK”的完整闭环：版本号递增 → 本地 ktlint/test/lint → `assembleRelease` → 用 `aapt2`/`apksigner` 核验包内版本、权限、ABI 与签名 → 推 main 等 CI 绿 → 打 tag 触发发布 → 下载 Release 资产二次复核。
它**不做** Play Store 上架、**不做**签名密钥生成与保管、**不修改** CI workflow 文件本身；只保证“打出来的包是这次提交的、版本号对、签名一致、资产真的打进去了”。

## 何时使用 (When to Use)

触发场景：

- “把这个版本发出去 / 打个 tag 发 Release”
- “`versionCode` 要不要改，不改会怎样”
- “Release 里的 APK 和本地 `assembleRelease` 是不是同一个签名”
- “怎么确认 121 个单词录音真的打进 APK 了”
- “`gh run watch` 报错 / 拿到的 run 是上一次的”
- “`./gradlew ... -q | tail -5` 没有任何输出，是不是挂了”

不要用：

- 需要生成/轮换 keystore、把密码写进仓库或 CI secret 设计；
- 需要 Play Store 内测轨道、分阶段发布；
- 只是本地 debug 安装调试（不需要 tag 与 Release）；
- 需要回滚已发布版本（走新的 `versionCode` 正向修复）。

## 工作流程 (Procedure)

1. **先读现状，别凭记忆发版**：
   `git status --short; git log --oneline -3; git tag -l; gh release list --repo <owner>/<repo>`
   `grep -n "versionCode\|versionName" app/build.gradle.kts`
   看最近一次 CI：`gh run list --repo <owner>/<repo> --limit 3 --json databaseId,status,conclusion,displayTitle --jq '.[] | "\(.databaseId) \(.status) \(.conclusion // "-") \(.displayTitle)"'`

2. **本地三项检查一次跑完（JDK 17 显式指定）**：
   `export JAVA_HOME="$(brew --prefix openjdk@17)" && export PATH="$JAVA_HOME/bin:$PATH" && ./gradlew :app:ktlintCheck :app:testDebugUnitTest :app:lintDebug 2>&1 | tail -25`
   构建输出必须出现 `BUILD SUCCESSFUL`。

3. **测试数量从 XML 汇总，不要只看 tail**（`-q` 会把统计吞掉）：
   遍历 `app/build/test-results/testDebugUnitTest/*.xml`，累加 `tests`/`failures`/`errors`/`skipped`，并打印每个 `testsuite` 的名字。需要重跑用 `./gradlew :app:testDebugUnitTest --rerun-tasks -q`（缓存命中时旧 XML 会骗人）。

4. **版本号决策 + 文档同批写（关键：文档在这一步就写完，绝不留到 tag 之后）**：`versionCode` 必须单调递增（本次 1→2），`versionName` 与将要打的 tag 一致（`1.1` ↔ `v1.1`）。只改 `versionName` 不改 `versionCode`，覆盖安装会失败。改版本号的同一工作区里立刻把 `.agentdocs/index.md` / `README.md` 的发版说明写好，让它和代码进同一个 commit——本次仍然拖到 Release 核验全部做完之后才 `git commit .agentdocs/index.md && git push`，`git log --oneline v1.1..main` 又多一条 docs commit，已是连续六轮重演（v1.1 发布后又在 `gh release download v1.1` 核验全部做完才 `git commit .agentdocs/index.md -m "docs: 记录发版流程与 versionCode 单调递增约定" && git push -q origin main`，`git log --oneline v1.1..main` 又多出一条 docs commit），说明“事后补”是必犯项，只能靠前置写死：`.agentdocs/index.md` 的改动必须与 `versionCode`/`versionName` 在同一次编辑会话里写完，`git add -A` 之后先跑 `git diff --cached --name-only | grep -E "^\.agentdocs/|^README"`，没命中就当场补写再提交（同一 commit）；提交后立刻用 `git show --name-only --format=%h HEAD | grep -E "^\.agentdocs/|README"` 复核。发布完成后再做一次终态自检：`git log --oneline v<ver>..main` 必须为空、`git status --short` 必须为空，非空就说明本轮又犯了这一条，只能显式记录并在下一版把文档与版本号一起升。写文档前先 `sed -n '<n-2>,<n+2>p' .agentdocs/index.md` 看清第 n 行是既有约束还是空行，再落笔（本次 `PUT 25.=25:` 又把“UI 只用 `androidx.tv.material3`、不要混入 `androidx.compose.material3`”整行盖成发版说明，靠 `git diff` 才发现）。

5. **本地出包并核验元数据与签名**：
   `./gradlew :app:assembleRelease -q`
   `ls -l app/build/outputs/apk/release/*.apk`
   `grep -E '"versionCode"|"versionName"|"outputFile"' app/build/outputs/apk/release/output-metadata.json`
   `"$HOME/Library/Android/sdk/build-tools/35.0.0/apksigner" verify --print-certs <apk> | grep "SHA-256 digest" | awk '{print $NF}'`
   多 ABI 拆包时每个 APK 都要验一遍。

6. **核验“东西真的在包里”**（这一步比 build 日志可靠）：
   `A=app/build/outputs/apk/release/app-arm64-v8a-release.apk`
   `echo "音标录音: $(unzip -l $A | grep -c 'assets/audio/phonemes/')  单词录音: $(unzip -l $A | grep -c 'assets/audio/words/')"`
   `"$HOME/Library/Android/sdk/build-tools/35.0.0/aapt2" dump badging $A | grep -E "package:|uses-permission|native-code"`
   `aapt2 dump permissions $A` 用于确认 `android.permission.INTERNET` 是否在（联网兜底发音必须要有）。

7. **提交前清构建目录，并确认没把密钥/产物带进去**：
   `rm -rf app/build build .gradle .kotlin && git add -A`
   `git diff --cached --name-only | grep -E "\.jks|keystore\.properties|/build/" || echo "OK"`
   `git diff --cached --name-only | grep -E "^\.agentdocs/|^README" || echo "文档没进发版 commit——现在就补进这个 commit，不要等 tag 之后"`
   第二条没命中就 `git add .agentdocs README.md` 后重跑，直到命中为止：只要文档进了发版 commit，就不存在 `main` 领先 tag 的状态，第 8 步的门禁也就必然通过。
   提交信息写清“改了什么 + 版本号”，例如 `feat: ... 版本升到 1.1`，并列出 versionCode/versionName。

8. **推 main，等 CI 绿再打 tag**（本轮的真实执行序列可作为正例模板：`git commit -q -m "feat: ... \n- versionCode 2 / versionName 1.1"` → `git push -q origin main` → `sleep 10 && ID=$(gh run list --limit 1 --json databaseId,headSha,event --jq '.[0].databaseId')` → `gh run watch "$ID" --exit-status --interval 15`；CI 绿之前打 tag 会让 Release 落在未验证的提交上）（`.agentdocs/index.md`、README 这类文档改动必须在**打 tag 之前**随发版 commit 一起推上去；推完立刻跑一条门禁，确认文档真的在最新提交里：`git show --name-only --format=%h origin/main | grep -E "^\.agentdocs/|README" || echo "文档没进发版 commit——先补进同一提交再打 tag"`；没命中就 `git add <docs> && git commit --amend --no-edit && git push -q --force-with-lease origin main` 再重新等 CI，绝不在 tag 之后另起 commit 补文档——tag 之后再补文档会让 `main` 领先 tag，Release 资产对应的是 tag 那个提交、不含该文档，且要多走一次 push + 多等一次 CI）：
   `git push -q origin main`
   `sleep 10` 后取本次 run（刚 push 时 run 可能还没创建）：
   `ID=$(gh run list --repo <owner>/<repo> --limit 1 --json databaseId,headSha,event --jq '.[0].databaseId')`
   `gh run watch "$ID" --repo <owner>/<repo> --exit-status --interval 15`

9. **打 annotated tag 触发发布**（打 tag 前先跑门禁，输出里必须看到 `.agentdocs/index.md` 或 README；没看到就先 `git add <docs> && git commit --amend --no-edit && git push -q --force-with-lease origin main` 并重新等 CI 绿。**门禁与 tag 必须写成同一条 `&&` 链**，拆成两条命令写已连续五轮失败：`git show --name-only --format=%h origin/main | grep -qE '^\.agentdocs/|README' && git tag -a v<ver> -m "<说明>" && git push -q origin v<ver> || echo "门禁未过：先 git add <docs> && git commit --amend --no-edit && git push -q --force-with-lease origin main，等 CI 绿再重跑本行"`——只有 `&&` 链能在门禁不命中时让 tag 根本不存在，靠“记得上一行先跑”永远会漏）：
   `git show --name-only --format=%h origin/main | grep -E "^\.agentdocs/|README"`
   本次又漏跑这条门禁，于是又一次在 tag 之后才 `git add .agentdocs/index.md && git commit -m "docs: 记录发版流程与 versionCode 单调递增约定" && git push -q origin main`，`main` 领先 tag 一个提交。门禁必须紧贴 tag 命令的**上一行**执行，不能靠记性。
   `git tag -a v1.1 -m "<应用名> v1.1\n\n- <变更点>"`
   `git push -q origin v1.1`
   确认 tag 落地：`git rev-parse --short v1.1` 与 `gh api repos/<owner>/<repo>/tags --jq '.[].name'`。
   打 tag 会再触发一次 release workflow，它与刚才 main push 的 run 是**两个不同的 run**，别去 watch 旧的那个（两者 `event` 都是 `push`：本次 `gh run list --limit 2` 输出 `42450119739 push completed bba7480` 与 main 的 run 无法用 `event` 区分，只能按 databaseId 取最新一条，再核对 `headSha[0:7]` 是 tag 指向的提交）：
   `sleep 10 && gh run list --repo <owner>/<repo> --limit 2 --json databaseId,event,status,headSha --jq '.[] | "\(.databaseId) \(.event) \(.status) \(.headSha[0:7])"'`
   取最新一条（本次为 `42450119739 push completed bba7480`），再 `gh run watch <id> --exit-status --interval 20`，输出应含 `✓ 校验` / `✓ 上传` / `✓ 发布到`。

10. **从 Release 下载回来复核，而不是相信 CI 日志**：
    `D="$PI_SCRATCH_DIR/v11-check" && rm -rf "$D" && mkdir -p "$D"`
    `gh release download v1.1 --repo <owner>/<repo> -D "$D"`
    对每个 APK 重跑第 5、6 步：`aapt2 dump badging` 看 `versionCode`/`versionName`、`native-code`、`INTERNET`，`apksigner verify --print-certs` 的 SHA-256 必须与本地 `assembleRelease` 完全一致，`unzip -l | grep -c` 的资产计数必须与本地相同。
    多 ABI 逐个复核的写法：`for f in "$D"/*.apk; do B=$(basename "$f"); echo "=== $B ($(du -h "$f" | cut -f1))"; "$HOME/Library/Android/sdk/build-tools/35.0.0/aapt2" dump badging "$f" 2>/dev/null | grep -E "^package:" | sed 's/ platformBuild.*//'; "$HOME/Library/Android/sdk/build-tools/35.0.0/aapt2" dump badging "$f" 2>/dev/null | grep -E "native-code|INTERNET"; "$HOME/Library/Android/sdk/build-tools/35.0.0/apksigner" verify --print-certs "$f" | grep "SHA-256 digest" | awk '{print $NF}'; done`。`sed 's/ platformBuild.*//'` 把 `platformBuildVersionCode/Name` 尾巴切掉，一行只留 `versionCode`/`versionName` 便于与本地 `output-metadata.json` 肉眼比对。
    结构确认：`gh release view v1.1 --repo <owner>/<repo> --json tagName,isDraft,assets --jq '"\(.tagName) draft=\(.isDraft)", (.assets[] | "  \(.name)  \(.size) bytes")'`

## 陷阱 (Pitfalls)

- **`gh run watch <id> --exit-status ... | grep -E "✓ 校验|X "` 后靠管道退出码判断成败**：管道的退出码取自最后一个命令（`grep`/`head`），`gh` 的失败状态被吞掉，run 红了也返回 0。要么 `set -o pipefail` 之后再接管道，要么管道跑完补一条硬判据：`gh run view <id> --repo <owner>/<repo> --json status,conclusion --jq '"\(.status) \(.conclusion)"'` 必须为 `completed success`，再 `gh release view v1.1 --json isDraft,assets` 确认 `isDraft=false` 且资产数对得上。
- **`./gradlew ... -q 2>&1 | tail -5` 无输出就当失败/成功**：`-q` 成功时几乎不打印。判据是产物（`output-metadata.json`、`ls *.apk`）与 `echo "exit=$?"`，不是 tail 的内容。
- **只跑 `assembleRelease` 不跑 `ktlintCheck`/`lintDebug`**：本地过了但 CI 卡在格式/lint，白等一轮。三项一起跑。
- **只信 `apksigner verify` 通过**：签名通过不代表版本号、权限、ABI 对。必须再 `aapt2 dump badging` 看 `package: ... versionCode='2' versionName='1.1'` 与 `native-code`。
- **用 `unzip -p <apk> AndroidManifest.xml | strings | grep -c INTERNET` 查权限**：包内 `AndroidManifest.xml` 是二进制 AXML，`strings` 只能捞到字符串池，计数既可能是 0 也可能重复命中，与“权限是否声明”无关。本次它返回 `1`、与真实结果恰好一致，最容易让人误以为该方法可用；判据一律换成 `"$HOME/Library/Android/sdk/build-tools/35.0.0/aapt2" dump permissions <apk> | grep INTERNET`（或 `dump badging` 里的 `uses-permission:` 行）。唯一判据是 `aapt2 dump permissions <apk>`（或 `aapt2 dump badging` 里的 `uses-permission:` 行），确认 `android.permission.INTERNET` 存在。本次又跑了一遍 `unzip -p $A AndroidManifest.xml | strings | grep -c INTERNET` 并得到 `INTERNET 权限: 1 处`，纯属巧合命中——这条命令一律不要写进脚本或检查清单，只保留 `aapt2 dump permissions`/`dump badging`。
- **`versionCode` 不递增**：同版本号覆盖安装直接失败；`versionName` 与 tag 不一致会让 Release 名和包内版本对不上。
- **`gh run list --limit 1` 拿到上一次的 run**：刚 `git push` 时新 run 尚未创建。先 `sleep 10`，并用 `headSha[0:7]` 匹配本次提交；把 `select(...)` 直接作用在数组上的 jq 写法（`select(.[0].headSha[0:7]=="bba7480")`）容易返回空，取不到就退回 `.[0].databaseId` 再核对 `headSha`。实测 `ID=$(gh run list --repo <owner>/<repo> --limit 1 --json databaseId,headSha,event --jq 'select(.[0].headSha[0:7]=="bba7480") | .[0].databaseId')` 这种写法**只在“最新一条 run 就是本次提交”时**才返回值；若最新 run 不是你的，`ID` 为空、后续 watch 全部无效，所以拿到 ID 后先 `echo "run=$ID"` 并在输出里核对 `headSha[0:7]`，对不上就退回 `--limit 3` 逐条看。
- **`git add -A` 前不清 `app/build build .gradle .kotlin`**：构建产物与缓存会被带进提交，diff 从几十行涨到几千行。
- **`git diff --cached --name-only | grep -E "\.jks|keystore\.properties|/build/"` 不查就提交**：签名文件/密码一旦进历史就只能重写历史。
- **`gh release download` 后只看文件大小**：体积对不代表内容对；必须重跑 `aapt2`/`apksigner`/`unzip -l` 三项，SHA-256 与本地不一致说明 CI 用了别的签名或缓存了旧产物。
- **用带行号的整行替换改文档时行号写错**（如 `PUT 25.=25:` 实际落在第 27 行）：会把相邻的既有约束行覆盖掉。四条硬规则：**优先 append，不要用行号 PUT 改 `.agentdocs/index.md`**——在目标小节末尾追加一条 bullet 即可；本次即使先 `Read offset=18 limit=14` 看清了第 25 行是既有约束，`PUT 25.=25:` 仍把“UI 只用 `androidx.tv.material3`、不要混入 `androidx.compose.material3`”整行盖成发版说明（连续三轮同一行被覆盖），最后只能靠 `git diff` + `grep -c "androidx.tv.material3，不要混入"` 才发现并写回；`PUT n.=n:` 是**替换**第 n 行、不是在其后插入；`PUT a.=b:`（a<b）是把第 a..b 行整段替换成给定内容，落笔前必须先 `Read` 该区间确认丢掉的是空行或可弃内容（本次 `PUT 33.=34:` 用两行 `versionCode`/`versionName` 覆盖 `build.gradle.kts` 第 33–34 行，事前 `Read offset=29 limit=6` 看过区间才没出事）；同一文件的多条 PUT 必须按**行号从大到小**写（先 27 再 25），一次调用里靠前的插入/替换会让后面的行号整体偏移一格。本次 `PUT 25.=25:`（发版说明）+ `PUT 27.=27:` 合并成一次调用，25 行既有的 UI 约束仍被盖掉，就是忽略了第二条。改完必须 `git diff <file> | grep -E "^[+-]"` 逐行核对，再 `grep -c "<原有约束片段>" <file>` 确认旧内容还在，最后单独 commit 并 `git status --short` 确认干净。
- **对同一文件连做多次行号 PUT**：本次先 `PUT 25.=25:` 插发版说明、再 `PUT 27.=27:` 补一条，第二次把第 25 行既有的“UI 只用 `androidx.tv.material3`、不要混入 `androidx.compose.material3`”约束整行盖掉，是 `git diff` 才发现的。规则：写之前先 `Read` 目标行上下各 2 行，确认第 n 行到底是既有约束还是空行（本次又在没 Read 的情况下 `PUT 25.=25:`，把 `androidx.tv.material3` 约束行整行盖成发版说明，只能靠随后 `Read` + `PUT 25.=25:` 写回原文 + `PUT 27.=27:` 放新内容才补救回来）；一个文件的多处改动合成**一次** PUT 写完；落笔后立刻 `sed -n '<n>p' <file> | cat -A | cut -c1-200` 看被覆盖行的原文，`git diff <file> | grep -E "^[+-]" | grep -v "^[+-][+-]"` 确认只有预期行变化，`grep -c "<原有约束片段>" <file>` 确认旧内容还在，再单独 `git commit` + `git push`，最后 `git status --short` 应为空。
- **被 `PUT n.=n:` 覆盖掉的原行怎么救**：不要凭记忆重打，先 `git diff <file> | grep -E "^[+-]" | grep -v "^[+-][+-]"` 看被删的 `-` 行原文，再用 `PUT n.=n:` 把原文逐字写回（本次是把“UI 只用 `androidx.tv.material3`、不要混入 `androidx.compose.material3`”整行写回第 25 行），然后两条同时成立才算修复：`grep -c "<原约束片段>" <file>` ≥1，且 `git diff <file>` 只剩预期新增行。
- **同一轮里把同一行“写坏→写回→再写坏”会白跑三次**：本次先 `PUT 25.=25:` 盖掉第 25 行 UI 约束，接着把同一条 `PUT 25.=25:` 原样重发一次（无任何效果），最后才用 `PUT 25.=25:`（写回原文）+ `PUT 27.=27:`（放新内容）补救，全过程靠 `Read offset=18 limit=14` 和 `git diff` 才发现。硬规则：**对 `.agentdocs/index.md` 这类规则文件优先 append 到小节末尾，永不按行号 PUT**；确实必须按行号改时，同一次 Edit 只发一条、改完立刻 `sed -n '<n>p' <file> | cat -A | cut -c1-200` + `git diff <file> | grep -E "^[+-]" | grep -v "^[+-][+-]"` 核对，再单独 commit，`git status --short` 必须为空。判断“写回成功”的唯一判据是 `grep -c "<原约束片段>" <file>` ≥1 **且** diff 中只有新增行。
- **文档改动和代码改动混在一个 commit**：发版后补文档要再走一次 push，容易忘记；文档（发版流程、versionCode 约定）应与代码一起或紧随其后提交并推送。
- **“先发版、回头补文档”是可预测的失败模式，不是偶发失误**：PhoneticsTV 已连续七轮在 Release 核验全部做完后才 `git add .agentdocs/index.md && git commit -m "docs: 记录发版流程与 versionCode 单调递增约定" && git push -q origin main`，每轮都让 `main` 领先 tag 一个提交。结论不要写成“下一轮要记得”，而要把顺序固化成不可绕过的骨架：**改版本号的同一次编辑会话里就写完 `.agentdocs/index.md` + README → 同一 commit 提交 → 推 main → 等 CI 绿 → 门禁 grep 命中 → 打 tag**；`git commit` 之后必须 `git log --oneline -1 --name-only | grep -E "^\.agentdocs/|README"` 确认文档就在这个 commit 里，否则当场 `git commit --amend --no-edit` 而不是另起一个 commit。发版结束的自检式：`git log --oneline v<ver>..main` 与 `git status --short` 必须都为空。
- **打完 tag 才推文档 commit**：本次 v1.1 发布后又单独 `git commit .agentdocs/index.md && git push origin main`，结果 `main` 领先 tag 一个提交，Release 资产对应的是 tag 那个提交、不含该文档改动。下一轮同项目发版时这个错又重演了一次（`.agentdocs/index.md` 的发版流程说明仍是 tag 之后才提交）。硬规则：`git tag -a v<ver>` **之前**必须 `git show --name-only --format=%h origin/main | grep -E "^\.agentdocs/|README"` 命中；万一已经 tag 了，只能接受偏差并 `git log --oneline v<ver>..main` 显式记录，下一版把版本号与文档一起升。**这条已连续四轮重演（v1.1 三次，加上本次在 `gh release download v1.1` 核验全部做完之后才 `git commit .agentdocs/index.md -m "docs: 记录发版流程与 versionCode 单调递增约定" && git push -q origin main`，`git log --oneline v1.1..main` 又多出一条 docs commit，验证第 5 条再次不成立）**，说明“下次记得”永远不成立。修法不是再加一次提醒，而是**把文档改动挪到流程最前面**：第 4 步改 `versionCode`/`versionName` 时就在同一工作区写 `.agentdocs/index.md`，跟代码一起 `git add -A && git commit`，这样根本不存在“tag 之后补文档”这个状态；核验完再回头补文档 = 必然 `main` 领先 tag。tag 之前再跑机械门禁：`git tag -a v<ver>` **之前**先跑 `git show --name-only --format=%h origin/main | grep -E '^\.agentdocs/|README'`，输出为空就 `git add <docs> && git commit --amend --no-edit && git push -q --force-with-lease origin main`，重新等 CI 绿（`gh run view <id> --json status,conclusion --jq '"\(.status) \(.conclusion)"'` 为 `completed success`）再打 tag；tag 推完立刻再跑一次 `git log --oneline v<ver>..main`，应无输出，有输出就是门禁漏了，当场记录偏差、不要再用一个事后 commit 去补。

## 验证 (Verification)

以下五条同时成立才算发版完成：

1. `git status --short` 无输出（工作区干净），`git tag -l` 含新 tag，`gh api repos/<owner>/<repo>/tags --jq '.[].name'` 远端也有。
2. `gh release view v1.1 --repo <owner>/<repo> --json isDraft,assets` 显示 `isDraft=false`，且 assets 数量等于预期 APK 数（拆包时通常 2 个），无 0 字节资产。
3. 从 Release 下载的每个 APK，`aapt2 dump badging` 输出含 `versionCode='2' versionName='1.1'`，`apksigner verify --print-certs` 的 `SHA-256 digest` 与本地 `assembleRelease` 产物逐字相同。
4. `unzip -l <release apk> | grep -c 'assets/audio/words/'` 等于词表数（本次 121，音标录音 `assets/audio/phonemes/` 计数同理），且 `aapt2 dump permissions` 含 `android.permission.INTERNET`。
5. `git log --oneline v1.1..main` 无输出（没有 tag 之后才补的文档/补丁 commit）；本次 v1.1 之后又单独 `git commit .agentdocs/index.md` 造成 `main` 领先 tag，属**未满足**该条——下一版务必把文档并入发版 commit，或显式记录这层偏差。
