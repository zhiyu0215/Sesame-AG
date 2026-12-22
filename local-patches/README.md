# local-patches —— 我们对上游的修改

这个目录保存本仓库相对上游 `Sesame-AG/Sesame-AG`（分支 `dev`）的**全部自定义修改**，以 git 补丁形式存放。

## 为什么用补丁而不是直接改文件

上游更新频繁，直接改文件会在下次同步时被覆盖或产生大量冲突。补丁只描述"我们改了什么"，
因此可以在上游最新代码上重放，既拿到上游的新功能，又保留我们的修改。
`.github/workflows/upstream-build.yml` 就是按这个思路工作的：拉上游最新代码 → 应用本目录的补丁 → 编译签名。

## 文件

| 文件 | 内容 |
| --- | --- |
| `0001-captcha-and-risk-center.patch` | 自动验证（滑块/拼图验证码）迁移 + 风控中心（命中即跳过当前任务） + 后台保活 |

## 补丁覆盖的改动

- 新增 `hook/captcha/` 共 19 个文件：从 `Dragon813/Sesame-GR` 迁移的验证码自动处理，已全部 Kotlin 化并适配 libxposed 102。
- 新增 `util/RiskReport.kt`、`util/TaskScope.kt`、`util/TaskRiskTrace.kt`：风控中心的结构化日志与「当前是哪条具体任务」的上下文。
- 新增 `util/SessionWakeLock.kt`：宿主进程初始化即持 `PARTIAL_WAKE_LOCK` 并续期，解决切后台任务暂停。
- 新增「应用更新」：`data/AppUpdateRepository.kt`（拉本仓库最新 Release + 带进度下载）、`ui/viewmodel/UpdateViewModel.kt`、`ui/screen/UpdateScreen.kt`、`util/ApkInstaller.kt`（FileProvider + 未知来源权限），清单新增 `REQUEST_INSTALL_PACKAGES` 与 `res/xml/update_file_paths.xml`；更多页面新增「应用更新」入口，GitHub 入口指向本仓库。
- 新增「任务黑名单」：`util/RiskBlacklist.kt`（全局跨账号，连续 3 次命中风控自动拉黑，命中即跳过并输出「命中黑名单，暂不执行」）、`ui/screen/RiskBlacklistScreen.kt`（列表页，可手动增删），路由 `AppRoute.TaskBlacklist`，入口在更多 → 工具。
- 修改 `LogCatalog`/`Log`（新增"风控中心"通道）、`RpcOfflineRisk`（`classify()` 区分硬拦截与业务限流，命中即跳过不暂停）、`BaseModel`（验证码开关、风控跳过开关、保持唤醒默认开）、`TaskFlow`（业务限流跳过当前条目并记风控日志、黑名单计数与拦截）、`TaskRunner`/`ApplicationHook`/`ApplicationResumeCoordinator`（存活锁续期）、`StoreAccess`/`Files`（二进制写入）、`ApplicationHook`（安装验证码 Hook）、`build.gradle.kts`（版本号不带 debug）、`ExecutionDigest`（失败明细整合成一行）、`AccountSlotRegistry`（可执行槽位上限 2 → 99）。

## 如何更新补丁

在本仓库工作区改完代码后，重新导出（会覆盖旧补丁）。注意补丁必须相对**上游**生成——提交过自己的修改后，HEAD 已不再是上游，直接 `git diff` 只会得到增量。

```bash
cd sesame-ag
git remote add upstream https://github.com/Sesame-AG/Sesame-AG.git   # 只需一次
git fetch upstream dev
BASE=$(git merge-base upstream/dev HEAD)                              # 上游基点，即分叉处
git add -A
git diff --cached --binary "$BASE" -- . ':(exclude)local-patches' ':(exclude).github' \
  > local-patches/0001-captcha-and-risk-center.patch
git reset
```

> 必须排除 `local-patches`（否则补丁会把自己包进去）和 `.github`（CI 配置属于本仓库，不该重放到上游代码里）。
> 导出后确认文件数正常（当前 62 个）：`grep -c '^diff --git' local-patches/0001-captcha-and-risk-center.patch`。
> 如果这个数明显偏小，说明 `BASE` 取错了（拿到的是自己的提交而不是上游）。

新增一组互相独立的改动时，建议用新编号文件（如 `0002-xxx.patch`），便于单独回退。

## 验证补丁能否应用

```bash
git clone --depth 1 --branch dev https://github.com/Sesame-AG/Sesame-AG.git /tmp/up
cd /tmp/up
git apply --check /path/to/sesame-ag/local-patches/*.patch
```

`--check` 通过即表示能干净应用；若报冲突，说明上游改动碰到了同一段代码，需要先在本仓库合并上游、重新导出补丁。
